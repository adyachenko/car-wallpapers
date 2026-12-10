package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.media.MediaScannerConnection;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Downloads one file at a time: into a temporary file (in the folder of its type itself when the app may write there,
 * else in the app's cache), checked by size and sha256 of the catalog, then renamed to {@code <folder>/<id>.<ext>} or
 * copied there as root, shown to the media scanner and reported to the service ({@code POST /api/downloads}). Also
 * keeps what is in the folders ({@link Local.State} per id) and which file is the background of Scoro UI, and sets
 * it ({@link Scoro}). The state lives on the main thread; the screen listens.
 */
final class Downloads {
    private static final String TAG = "Wallpapers";
    private static final String KNOWN = "hashes.tsv";
    private static final long PROGRESS_EVERY_MS = 250;

    /** Bytes so far of a download; {@code done < 0} while it waits for its turn. */
    static final class Progress {
        final long done;
        final long total;

        Progress(long done, long total) {
            this.done = done;
            this.total = total;
        }

        boolean queued() {
            return done < 0;
        }

        int percent() {
            return total <= 0 || done < 0 ? 0 : (int) Math.min(100, done * 100 / total);
        }
    }

    private static final class Cancelled extends IOException {
        private static final long serialVersionUID = 1L;
    }

    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    /** Listing the folder, hashing, deleting: apart from WORK, so the screen updates during a long download. */
    private static final ExecutorService SCAN = Executors.newSingleThreadExecutor();
    /** Download marks for the service: never in the way of the files. */
    private static final ExecutorService REPORT = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Object KNOWN_LOCK = new Object();
    private static final Set<String> cancelled = ConcurrentHashMap.newKeySet();

    // Main thread only.
    private static final Map<String, Progress> active = new HashMap<>();
    private static final Map<String, String> errors = new HashMap<>();
    private static Map<String, Local.State> states = Collections.emptyMap();
    /** Folder path to what is wrong with it. */
    private static Map<String, String> folderErrors = Collections.emptyMap();
    private static boolean scanned;
    /** The background of Scoro UI without its stamp; null when unknown or there is no Scoro UI. */
    private static String wallpaper;
    /** Ids being set as the background. */
    private static final Set<String> applying = new java.util.HashSet<>();
    private static Runnable listener;

    private Downloads() {
    }

    // ---- state for the screen (main thread) ----

    static void setListener(Runnable l) {
        listener = l;
    }

    static Local.State state(String id) {
        Local.State s = states.get(id);
        return s == null ? Local.State.NONE : s;
    }

    /** Ids with a file in the folder, old or current. */
    static Set<String> present() {
        Set<String> out = new java.util.HashSet<>();
        for (Map.Entry<String, Local.State> e : states.entrySet()) {
            if (e.getValue() == Local.State.DOWNLOADED || e.getValue() == Local.State.OUTDATED) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    static Progress progress(String id) {
        return active.get(id);
    }

    static String error(String id) {
        String e = errors.get(id);
        return e == null ? "" : e;
    }

    /** Folder path to what is wrong with it; empty when the folders are fine. */
    static Map<String, String> folderErrors() {
        return folderErrors;
    }

    static boolean scanned() {
        return scanned;
    }

    /** The Scoro UI setting that shows the file of {@code item} in its folder; null when Scoro UI does not list it. */
    static String wallpaperValue(Context c, Catalog.Item item) {
        return Scoro.value(Prefs.folder(c, item.type), item.fileName(), item.type);
    }

    /** Whether the downloaded file of {@code item} is the background of Scoro UI now. */
    static boolean isWallpaper(Context c, Catalog.Item item) {
        String v = wallpaperValue(c, item);
        return v != null && v.equals(wallpaper) && state(item.id) == Local.State.DOWNLOADED;
    }

    /** Whether Scoro UI answered the last time its background was read. */
    static boolean scoro() {
        return wallpaper != null;
    }

    static boolean applying(String id) {
        return applying.contains(id);
    }

    /** A wallpaper is downloading or being set: ending the process now would break it. */
    static boolean busy() {
        return !active.isEmpty() || !applying.isEmpty();
    }

    // ---- actions (main thread) ----

    /**
     * Lists the folders against {@code catalog}, hashing files that changed since last time, and reads the background
     * of Scoro UI. Until it once succeeds, first moves the files from the old default folders.
     */
    static void refresh(Context c, Catalog catalog) {
        Context app = c.getApplicationContext();
        List<Catalog.Type> move = new ArrayList<>();
        for (Catalog.Type type : Catalog.Type.values()) {
            if (Prefs.oldFolderPending(app, type)) {
                move.add(type);
            }
        }
        Map<String, List<Catalog.Item>> byFolder = new LinkedHashMap<>();
        for (Catalog.Item it : catalog.items) {
            String path = Prefs.folder(app, it.type);
            List<Catalog.Item> list = byFolder.get(path);
            if (list == null) {
                list = new ArrayList<>();
                byFolder.put(path, list);
            }
            list.add(it);
        }
        SCAN.execute(() -> {
            if (moveOld(app, move)) {
                Prefs.setOldFoldersMoved(app);
            }
            scan(app, byFolder);
        });
    }

    /** Rereads the background of Scoro UI, after it changed there. */
    static void refreshWallpaper(Context c) {
        Context app = c.getApplicationContext();
        SCAN.execute(() -> {
            String w = Scoro.current(app);
            post(() -> wallpaper = w);
        });
    }

    /** Makes the downloaded file of {@code item} the background of Scoro UI. */
    static void setWallpaper(Context c, Catalog.Item item) {
        Context app = c.getApplicationContext();
        String value = wallpaperValue(app, item);
        if (value == null || applying.contains(item.id)) {
            return;
        }
        errors.remove(item.id);
        applying.add(item.id);
        changed();
        SCAN.execute(() -> {
            Root.Result r = Scoro.set(value);
            String now = r.ok() ? Scoro.current(app) : null;
            if (!r.ok()) {
                Log.w(TAG, "wallpaper " + item.id + ": " + r.error());
            }
            post(() -> {
                applying.remove(item.id);
                if (r.ok()) {
                    wallpaper = now != null ? now : value;
                } else {
                    errors.put(item.id, "Не поставилось фоном: " + r.error());
                }
            });
        });
    }

    /** {@code catalogUrl}: where the catalog of {@code item} came from, for {@code api/downloads}. */
    static void download(Context c, String catalogUrl, Catalog.Item item) {
        if (active.containsKey(item.id)) {
            return;
        }
        Context app = c.getApplicationContext();
        String path = Prefs.folder(app, item.type);
        cancelled.remove(item.id);
        errors.remove(item.id);
        active.put(item.id, new Progress(-1, item.size));
        changed();
        WORK.execute(() -> fetch(app, catalogUrl, item, path));
    }

    static void cancel(String id) {
        if (active.containsKey(id)) {
            cancelled.add(id);
        }
    }

    static void delete(Context c, Catalog.Item item) {
        Context app = c.getApplicationContext();
        String path = Prefs.folder(app, item.type);
        errors.remove(item.id);
        SCAN.execute(() -> remove(app, item, path));
    }

    // ---- work (background) ----

    /** {@code byFolder}: the items of the catalog by the folder of their type. */
    private static void scan(Context c, Map<String, List<Catalog.Item>> byFolder) {
        Map<String, Local.State> out = new HashMap<>();
        Map<String, String> problems = new LinkedHashMap<>();
        for (Map.Entry<String, List<Catalog.Item>> f : byFolder.entrySet()) {
            try {
                scan(c, new Folder(f.getKey()), f.getValue(), out);
            } catch (IOException e) {
                Log.w(TAG, "scan " + f.getKey() + ": " + e);
                problems.put(f.getKey(), Net.message(e));
            }
        }
        String w = Scoro.current(c);
        MAIN.post(() -> {
            states = out;
            folderErrors = problems;
            wallpaper = w;
            scanned = true;
            changed();
        });
    }

    /**
     * Moves the files of the {@code types} (by extension) from the old default folders, which only the app wrote to, to
     * the folders of their type now, with their cached sha256. A file of the same name already there stays where it
     * is. False when a folder failed: the next refresh tries again.
     */
    private static boolean moveOld(Context c, List<Catalog.Type> types) {
        boolean ok = true;
        for (Catalog.Type type : types) {
            Folder from = new Folder(Prefs.oldFolder(type));
            Folder to = new Folder(Prefs.folder(c, type));
            if (from.dir.equals(to.dir)) {
                continue;
            }
            try {
                for (String name : from.files(type)) {
                    if (!to.take(new File(from.dir, name), name)) {
                        continue;
                    }
                    String mime = type.mime(type.extension(name));
                    synchronized (KNOWN_LOCK) {
                        Map<String, Local.Known> known = loadKnown(c);
                        Local.Known k = known.remove(from.path(name));
                        if (k != null) {
                            known.put(to.path(name), k);
                            saveKnown(c, known);
                        }
                    }
                    MediaScannerConnection.scanFile(c, new String[] {from.path(name), to.path(name)},
                            new String[] {mime, mime}, null);
                    Log.i(TAG, "moved " + name + " to " + to.dir);
                }
                // only an empty folder goes
                from.dir.delete();
            } catch (IOException e) {
                Log.w(TAG, "moving " + from.dir + ": " + e);
                ok = false;
            }
        }
        return ok;
    }

    private static void scan(Context c, Folder folder, List<Catalog.Item> items, Map<String, Local.State> out)
            throws IOException {
        Map<String, Local.Entry> files = folder.list(Local.names(items));
        synchronized (KNOWN_LOCK) {
            Map<String, Local.Known> known = loadKnown(c);
            boolean dirty = false;
            try {
                for (Catalog.Item item : items) {
                    Local.Entry e = files.get(item.id);
                    String key = folder.path(item.fileName());
                    Local.State s = Local.classify(item, e, known.get(key));
                    if (s == Local.State.UNKNOWN) {
                        Local.Known k = new Local.Known(e.size, e.mtime, folder.sha256(item.fileName()));
                        known.put(key, k);
                        dirty = true;
                        s = Local.classify(item, e, k);
                    }
                    out.put(item.id, s);
                }
            } finally {
                if (dirty) {
                    saveKnown(c, known);
                }
            }
        }
    }

    private static void fetch(Context c, String catalogUrl, Catalog.Item item, String path) {
        post(() -> active.put(item.id, new Progress(0, item.size)));
        Folder folder = new Folder(path);
        File tmp = null;
        try {
            boolean direct = folder.writable();
            if (direct) {
                tmp = new File(folder.dir, "." + item.fileName() + ".part");
            } else {
                File dir = new File(c.getCacheDir(), "download");
                if (!dir.isDirectory() && !dir.mkdirs()) {
                    throw new IOException("нет места для временного файла");
                }
                tmp = new File(dir, item.fileName() + ".part");
            }
            String sha = save(item, tmp);
            String bad = Hashes.mismatch(tmp.length(), sha, item.size, item.sha256);
            if (bad != null) {
                throw new IOException("файл не прошёл проверку: " + bad);
            }
            folder.place(tmp, item.fileName());
            tmp = null;
            Map<String, Local.Entry> placed = folder.list(Local.names(Collections.singletonList(item)));
            Local.Entry e = placed.get(item.id);
            if (e != null) {
                synchronized (KNOWN_LOCK) {
                    Map<String, Local.Known> known = loadKnown(c);
                    known.put(folder.path(item.fileName()), new Local.Known(e.size, e.mtime, item.sha256));
                    saveKnown(c, known);
                }
            }
            MediaScannerConnection.scanFile(c, new String[] {folder.path(item.fileName())},
                    new String[] {item.mime()}, null);
            Log.i(TAG, "downloaded " + item.id + " to " + path);
            String value = Scoro.value(path, item.fileName(), item.type);
            if (value != null && value.equals(Scoro.current(c))) {
                // a new version of the background: a new stamp makes Scoro UI read the file again
                Root.Result r = Scoro.set(value);
                if (!r.ok()) {
                    Log.w(TAG, "wallpaper " + item.id + " again: " + r.error());
                }
            }
            report(c, catalogUrl, item.id);
            post(() -> {
                active.remove(item.id);
                Map<String, Local.State> s = new HashMap<>(states);
                s.put(item.id, Local.State.DOWNLOADED);
                states = s;
            });
        } catch (Cancelled e) {
            post(() -> active.remove(item.id));
        } catch (IOException e) {
            Log.w(TAG, "download " + item.id + ": " + e);
            String why = Net.message(e);
            post(() -> {
                active.remove(item.id);
                errors.put(item.id, "Не скачалось: " + why);
            });
        } finally {
            if (tmp != null) {
                tmp.delete();
            }
            cancelled.remove(item.id);
        }
    }

    /** One more full download for the counter of the catalog; a failure only goes to the log. */
    private static void report(Context c, String catalogUrl, String id) {
        String client = Prefs.client(c);
        REPORT.execute(() -> {
            try {
                Api.reportDownload(catalogUrl, id, client);
            } catch (IOException | IllegalArgumentException e) {
                Log.i(TAG, "download mark " + id + ": " + e);
            }
        });
    }

    /** The file into {@code tmp}; its sha256. */
    private static String save(Catalog.Item item, File tmp) throws IOException {
        HttpURLConnection conn = Net.open(item.file);
        MessageDigest d = Hashes.sha256();
        long last = 0;
        try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cancelled.contains(item.id)) {
                    throw new Cancelled();
                }
                total += n;
                if (total > item.size) {
                    throw new IOException("файл больше, чем в каталоге");
                }
                out.write(buf, 0, n);
                d.update(buf, 0, n);
                long now = System.currentTimeMillis();
                if (now - last >= PROGRESS_EVERY_MS) {
                    last = now;
                    long done = total;
                    post(() -> active.put(item.id, new Progress(done, item.size)));
                }
            }
        } finally {
            conn.disconnect();
        }
        return Hashes.hex(d.digest());
    }

    private static void remove(Context c, Catalog.Item item, String path) {
        Folder folder = new Folder(path);
        try {
            String value = Scoro.value(path, item.fileName(), item.type);
            boolean background = value != null && value.equals(Scoro.current(c));
            if (background) {
                Root.Result r = Scoro.set(Scoro.DEFAULT);
                if (!r.ok()) {
                    throw new IOException("не удалось вернуть стандартный фон: " + r.error());
                }
                post(() -> wallpaper = Scoro.DEFAULT);
            }
            folder.delete(item.fileName());
            synchronized (KNOWN_LOCK) {
                Map<String, Local.Known> known = loadKnown(c);
                if (known.remove(folder.path(item.fileName())) != null) {
                    saveKnown(c, known);
                }
            }
            // Scanning a missing file takes it out of the media store.
            MediaScannerConnection.scanFile(c, new String[] {folder.path(item.fileName())},
                    new String[] {item.mime()}, null);
            post(() -> {
                Map<String, Local.State> s = new HashMap<>(states);
                s.put(item.id, Local.State.NONE);
                states = s;
            });
        } catch (IOException e) {
            post(() -> errors.put(item.id, "Не удалилось: " + Net.message(e)));
        }
    }

    private static Map<String, Local.Known> loadKnown(Context c) {
        try {
            return Local.parseKnown(CatalogStore.read(new File(c.getFilesDir(), KNOWN)));
        } catch (IOException e) {
            return new HashMap<>();
        }
    }

    private static void saveKnown(Context c, Map<String, Local.Known> known) {
        try {
            CatalogStore.write(new File(c.getFilesDir(), KNOWN), Local.formatKnown(known));
        } catch (IOException e) {
            Log.w(TAG, "saving hashes: " + e);
        }
    }

    /** Runs {@code r} on the main thread, then tells the screen. */
    private static void post(Runnable r) {
        MAIN.post(() -> {
            r.run();
            changed();
        });
    }

    private static void changed() {
        if (listener != null) {
            listener.run();
        }
    }
}
