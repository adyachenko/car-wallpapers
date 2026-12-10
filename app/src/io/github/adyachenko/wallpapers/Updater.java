package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Updates of the app from app/latest.json next to the catalog ({@link UpdateManifest}): the APK into
 * files/update/, checked by size and sha256 from the manifest and by package name and versionCode, then
 * "pm install" through su. The app signature guards the APK itself: pm refuses one signed by another key.
 * Opening the screen has a newer APK ready; leaving it installs that, unseen, unless the screen is back by then.
 * A version that failed its check or install is not tried by itself again. The state the screen shows lives in
 * {@link Prefs}.
 */
final class Updater {
    private static final String TAG = "Wallpapers";
    private static final int MANIFEST_MAX_BYTES = 64 * 1024;
    private static final long INSTALL_TIMEOUT_SEC = 90;
    private static final String DIR = "update";

    enum Mode {
        /** Look only: "Проверить", another catalog address. */
        CHECK,
        /** Look, and download and check a newer APK: the screen opened. */
        PREPARE,
        /** Everything, now: "Установить". */
        INSTALL,
        /** Everything, unless the screen is shown again: the screen left. */
        AUTO,
    }

    enum Phase { IDLE, CHECKING, DOWNLOADING, INSTALLING }

    private static final Object LOCK = new Object();
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Phase phase = Phase.IDLE;
    /** The screen is in front: an install by itself would close it under the driver's finger. */
    private static volatile boolean foreground;
    /** Told on the main thread whenever the state changes; set by the screen while it is shown. */
    private static Runnable listener;

    private Updater() {
    }

    static Phase phase() {
        return phase;
    }

    static void setForeground(boolean shown) {
        foreground = shown;
    }

    /**
     * {@code m}, the newer version saved by the last check, failed its check or install: it does not install by
     * itself.
     */
    static boolean stuck(Context c, UpdateManifest m) {
        return m != null && Prefs.updateFailed(c) == m.versionCode;
    }

    /** Main thread only. */
    static void setListener(Runnable l) {
        listener = l;
    }

    static void runAsync(Context c, Mode mode) {
        Context app = c.getApplicationContext();
        WORK.execute(() -> run(app, mode));
    }

    /** The newer version saved by the last check, or null. */
    static UpdateManifest available(Context c) {
        String raw = Prefs.updateAvailable(c);
        int nl = raw.indexOf('\n');
        if (nl < 0) {
            return null;
        }
        try {
            UpdateManifest m = UpdateManifest.parse(raw.substring(nl + 1), raw.substring(0, nl));
            // Saved before this version was installed over the one that found it: nothing to offer any more.
            return m.newerThan(installedCode(c)) ? m : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** One check, and the download and install for INSTALL. Blocks; one at a time. */
    static void run(Context c, Mode mode) {
        synchronized (LOCK) {
            try {
                step(c, mode);
            } finally {
                setPhase(Phase.IDLE);
            }
        }
    }

    private static void step(Context c, Mode mode) {
        setPhase(Phase.CHECKING);
        String latest;
        String text;
        UpdateManifest m;
        try {
            latest = UpdateManifest.latestUrl(Prefs.catalogUrl(c));
            text = new String(Net.fetch(latest, MANIFEST_MAX_BYTES), StandardCharsets.UTF_8);
            m = UpdateManifest.parse(text, latest);
        } catch (IOException e) {
            Prefs.setUpdateError(c, "Не удалось проверить обновления: " + Net.message(e));
            return;
        } catch (IllegalArgumentException e) {
            Prefs.setUpdateError(c, "Не удалось проверить обновления: " + e.getMessage());
            return;
        }
        Prefs.setUpdateChecked(c, System.currentTimeMillis());
        Prefs.setUpdateError(c, "");
        if (!m.newerThan(installedCode(c))) {
            Prefs.setUpdateAvailable(c, "");
            clean(c, null);
            return;
        }
        Prefs.setUpdateAvailable(c, latest + "\n" + text);
        if (mode == Mode.CHECK || (mode != Mode.INSTALL && Prefs.updateFailed(c) == m.versionCode)) {
            return;
        }

        setPhase(Phase.DOWNLOADING);
        File apk;
        try {
            apk = download(c, m);
        } catch (IOException e) {
            Prefs.setUpdateError(c, "Не удалось скачать обновление: " + Net.message(e));
            return;
        }
        String bad = verify(c, m, apk);
        if (bad != null) {
            apk.delete();
            Prefs.setUpdateFailed(c, m.versionCode);
            Prefs.setUpdateError(c, "Обновление не прошло проверку: " + bad);
            return;
        }
        if (mode == Mode.PREPARE || (mode == Mode.AUTO && foreground)) {
            return;
        }

        setPhase(Phase.INSTALLING);
        Log.i(TAG, "installing " + m.versionName);
        // -S with stdin: the package manager cannot read the app's own files; root reads it for it. On success
        // the system ends this process to start the new version.
        Root.Result r = Root.run("pm install -r -S " + m.size + " < " + Root.quote(apk.getPath()), INSTALL_TIMEOUT_SEC);
        if (r.ok() && r.out.contains("Success")) {
            return;
        }
        Prefs.setUpdateFailed(c, m.versionCode);
        Prefs.setUpdateError(c, "Не удалось установить обновление: " + r.error());
    }

    static long installedCode(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).getLongVersionCode();
        } catch (PackageManager.NameNotFoundException e) {
            return 0;
        }
    }

    static String installedName(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "?";
        }
    }

    /** The APK of {@code m} in files/update/, downloaded unless already there; other files there go. */
    private static File download(Context c, UpdateManifest m) throws IOException {
        File dir = new File(c.getFilesDir(), DIR);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("нет места для файла");
        }
        File apk = new File(dir, m.fileName());
        clean(c, apk);
        if (apk.isFile() && Hashes.check(apk, m.size, m.sha256) == null) {
            return apk;
        }
        File part = new File(dir, m.fileName() + ".part");
        HttpURLConnection conn = Net.open(m.url);
        try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(part)) {
            byte[] buf = new byte[16 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > m.size) {
                    throw new IOException("файл больше, чем в latest.json");
                }
                out.write(buf, 0, n);
            }
        } finally {
            conn.disconnect();
        }
        if (!part.renameTo(apk)) {
            throw new IOException("не удалось сохранить файл");
        }
        return apk;
    }

    /** Null if the file is the APK the manifest describes, else what is wrong. */
    private static String verify(Context c, UpdateManifest m, File apk) {
        String bad;
        try {
            bad = Hashes.check(apk, m.size, m.sha256);
        } catch (IOException e) {
            return "файл не читается";
        }
        if (bad != null) {
            return bad;
        }
        PackageInfo info = c.getPackageManager().getPackageArchiveInfo(apk.getPath(), 0);
        if (info == null) {
            return "файл не читается как APK";
        }
        if (!c.getPackageName().equals(info.packageName)) {
            return "чужой пакет " + info.packageName;
        }
        if (info.getLongVersionCode() != m.versionCode) {
            return "versionCode " + info.getLongVersionCode() + " вместо " + m.versionCode;
        }
        return null;
    }

    /** Removes everything in files/update/ but {@code keep}. */
    private static void clean(Context c, File keep) {
        File[] files = new File(c.getFilesDir(), DIR).listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (!f.equals(keep)) {
                f.delete();
            }
        }
    }

    private static void setPhase(Phase p) {
        phase = p;
        MAIN.post(() -> {
            if (listener != null) {
                listener.run();
            }
        });
    }
}
