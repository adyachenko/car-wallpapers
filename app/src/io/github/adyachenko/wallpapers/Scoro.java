package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.Uri;
import android.provider.Settings;
import android.util.Log;

import java.io.File;
import java.util.Calendar;
import java.util.Locale;

/**
 * Scoro UI, the home screen of the Lunaris firmware ({@code ru.scoro.launcher}). It lists pictures in
 * {@code /sdcard/scorowp} and its subfolders and videos in {@code /sdcard/scorowp/video} and its subfolders, and shows
 * the one named by its setting {@code launcher.wallpaper}: {@code file:<path>}, {@code video:<path>} (paths from those
 * folders) or a picture of its own, such as {@code wallpaper}, optionally followed by {@code #<stamp>}. Anyone may read
 * its settings; writing them takes the launcher's signature, so the app writes the background as root. It is day or
 * night by its setting {@code ui.theme_mode}; the app takes the same colours.
 */
final class Scoro {
    private static final String TAG = "Wallpapers";
    private static final String STORAGE = "/storage/emulated/0";
    /** Where Scoro UI looks for pictures. */
    static final String DIR = STORAGE + "/scorowp";
    /** Where Scoro UI looks for videos. */
    static final String VIDEO_DIR = DIR + "/video";
    /** The background Scoro UI comes with. */
    static final String DEFAULT = "wallpaper";
    /** The package of Scoro UI: its fonts and its own backgrounds are read from it. */
    static final String PACKAGE = "ru.scoro.launcher";
    /** Scoro UI sends it to every app when it turns day or night. */
    static final String ACTION_THEME = "ru.scoro.action.THEME";
    private static final String NAME_URI = "content://ru.scoro.x50.wallpaper/name";
    private static final String SETTINGS = "content://ru.scoro.x50.settings";
    private static final String SETTING_URI = SETTINGS + "/key/";
    private static final String WALLPAPER_KEY = "launcher.wallpaper";
    private static final String THEME_KEY = "ui.theme_mode";
    private static final String DAY_FROM_KEY = "ui.theme_day_from";
    private static final String DAY_TO_KEY = "ui.theme_day_to";
    /** Day or night of the car, as the firmware sets it: "day", "night" or nothing. */
    static final String CAR_DAY_NIGHT = "day_night_mode";
    private static final long ROOT_TIMEOUT_SEC = 30;

    private Scoro() {
    }

    /** {@code /sdcard/…} and {@code /storage/self/primary/…} as {@code /storage/emulated/0/…}, without a trailing slash. */
    static String normalize(String path) {
        String p = path.trim();
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        for (String alias : new String[] {"/sdcard", "/mnt/sdcard", "/storage/self/primary"}) {
            if (p.equals(alias) || p.startsWith(alias + "/")) {
                return STORAGE + p.substring(alias.length());
            }
        }
        return p;
    }

    /**
     * The setting that shows {@code fileName} of {@code folder} as the background; null when Scoro UI does not list
     * that folder for files of {@code type}.
     */
    static String value(String folder, String fileName, Catalog.Type type) {
        String f = normalize(folder);
        String base = type == Catalog.Type.VIDEO ? VIDEO_DIR : DIR;
        String prefix = type == Catalog.Type.VIDEO ? "video:" : "file:";
        if (f.equals(base)) {
            return prefix + fileName;
        }
        if (!f.startsWith(base + "/")) {
            return null;
        }
        String sub = f.substring(base.length() + 1);
        if (sub.isEmpty() || sub.contains("/") || type == Catalog.Type.IMAGE && sub.equals("video")) {
            return null;
        }
        return prefix + sub + "/" + fileName;
    }

    /** Whether Scoro UI lists files of {@code type} kept in {@code folder}. */
    static boolean lists(String folder, Catalog.Type type) {
        return value(folder, "x", type) != null;
    }

    /** The file a background setting (without its stamp) shows; null for the launcher's own pictures. */
    static File file(String value) {
        if (value == null || value.contains("..")) {
            return null;
        }
        if (value.startsWith("video:") && value.length() > 6) {
            return new File(VIDEO_DIR, value.substring(6));
        }
        if (value.startsWith("file:") && value.length() > 5) {
            return new File(DIR, value.substring(5));
        }
        return null;
    }

    /** Whether a background setting names a picture of the launcher itself: {@code wallpaper}, {@code wp1}… */
    static boolean builtIn(String value) {
        return value != null && (value.equals(DEFAULT) || value.matches("wp[0-9]{1,3}"));
    }

    /** The setting without its {@code #<stamp>}; "" for none. */
    static String name(String stored) {
        if (stored == null) {
            return "";
        }
        int hash = stored.indexOf('#');
        return hash < 0 ? stored : stored.substring(0, hash);
    }

    /**
     * The root command that sets the background to {@code value}. A new stamp makes Scoro UI read the file again even
     * when the name is the same, as after a new version of the file.
     */
    static String setCommand(String value, long stamp) {
        return "content update --uri " + SETTING_URI + WALLPAPER_KEY + " --bind "
                + Root.quote("value:s:" + value + "#" + stamp);
    }

    static Uri nameUri() {
        return Uri.parse(NAME_URI);
    }

    /** The settings of Scoro UI, with their keys below it: watched to follow its day and night. */
    static Uri settingsUri() {
        return Uri.parse(SETTINGS);
    }

    /** The background now, without its stamp; null when there is no Scoro UI or it does not answer. Blocks. */
    static String current(Context c) {
        String v = read(c, nameUri());
        return v == null ? null : name(v);
    }

    /** A setting of Scoro UI; null when there is no Scoro UI or it does not answer. */
    private static String setting(Context c, String key) {
        return read(c, Uri.parse(SETTING_URI + key));
    }

    private static String read(Context c, Uri uri) {
        try (Cursor cur = c.getContentResolver().query(uri, null, null, null, null)) {
            if (cur == null || !cur.moveToFirst()) {
                return null;
            }
            int col = cur.getColumnIndex("value");
            return col < 0 ? null : cur.getString(col);
        } catch (RuntimeException e) {
            Log.i(TAG, "scoro " + uri + ": " + e);
            return null;
        }
    }

    /** Sets the background to {@code value} as root. Blocks. */
    static Root.Result set(String value) {
        return Root.run(setCommand(value, System.currentTimeMillis()), ROOT_TIMEOUT_SEC);
    }

    /** Whether Scoro UI is in its night colours now; night when there is no Scoro UI. */
    static boolean dark(Context c) {
        String mode = setting(c, THEME_KEY);
        if (mode == null) {
            return true;
        }
        String car = null;
        int ui = 0;
        try {
            car = Settings.System.getString(c.getContentResolver(), CAR_DAY_NIGHT);
            ui = Settings.Secure.getInt(c.getContentResolver(), "ui_night_mode", 0);
        } catch (RuntimeException e) {
            Log.i(TAG, "day or night: " + e);
        }
        boolean config = (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        return dark(mode, setting(c, DAY_FROM_KEY), setting(c, DAY_TO_KEY),
                Calendar.getInstance().get(Calendar.HOUR_OF_DAY), car, ui, config);
    }

    /**
     * Night as Scoro UI decides it. {@code mode}: {@code NIGHT}, {@code DAY}, {@code AUTO} (day from {@code dayFrom}
     * to {@code dayTo}, "08:00" and "21:00" when unset, at the hour {@code hour}) or {@code CAR}, the default: the
     * car's {@code day_night_mode} ("day"/"night"), else {@code ui_night_mode} of Android (1 day, 2 night), else the
     * night flag of the configuration.
     */
    static boolean dark(String mode, String dayFrom, String dayTo, int hour, String car, int uiNightMode,
            boolean configNight) {
        String m = mode == null ? "" : mode.trim().toUpperCase(Locale.ROOT);
        if (m.equals("NIGHT")) {
            return true;
        }
        if (m.equals("DAY")) {
            return false;
        }
        if (m.equals("AUTO")) {
            int from = hour(dayFrom, 8);
            int to = hour(dayTo, 21);
            boolean day = from > to ? hour >= from || hour < to : hour >= from && hour < to;
            return !day;
        }
        String cm = car == null ? "" : car.trim();
        if (cm.equals("day")) {
            return false;
        }
        if (cm.equals("night")) {
            return true;
        }
        if (uiNightMode == 2) {
            return true;
        }
        return uiNightMode != 1 && configNight;
    }

    /** The hour of "HH:MM": {@code fallback} when unset, 0 when unreadable, as in Scoro UI. */
    private static int hour(String time, int fallback) {
        if (time == null) {
            return fallback;
        }
        int colon = time.indexOf(':');
        try {
            return Integer.parseInt((colon < 0 ? time : time.substring(0, colon)).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
