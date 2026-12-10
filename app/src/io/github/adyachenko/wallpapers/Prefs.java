package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.content.SharedPreferences;

/** Settings and the state of the update check. */
final class Prefs {
    static final String DEFAULT_CATALOG = Site.URL + "/catalog.json";
    /** Folders Scoro UI lists (see {@link Scoro}). */
    static final String DEFAULT_VIDEO_FOLDER = Scoro.VIDEO_DIR + "/Wallpapers";
    static final String DEFAULT_IMAGE_FOLDER = Scoro.DIR + "/Wallpapers";
    /** The folders of versions before 1.5: Scoro UI does not list them, their files move to the new ones. */
    static final String OLD_VIDEO_FOLDER = "/storage/emulated/0/Movies/Wallpapers";
    static final String OLD_IMAGE_FOLDER = "/storage/emulated/0/Pictures/Wallpapers";

    private static final String FILE = "wallpapers";
    private static final String CATALOG_URL = "catalog_url";
    private static final String VIDEO_FOLDER = "video_folder";
    private static final String IMAGE_FOLDER = "image_folder";
    private static final String SORT = "sort";
    private static final String CLIENT = "client";
    private static final String UPDATE_CHECKED = "update_checked";
    private static final String UPDATE_AVAILABLE = "update_available";
    private static final String UPDATE_ERROR = "update_error";
    private static final String UPDATE_FAILED = "update_failed";
    private static final String OLD_FOLDERS_MOVED = "old_folders_moved";

    private Prefs() {
    }

    private static SharedPreferences p(Context c) {
        return c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static String catalogUrl(Context c) {
        return p(c).getString(CATALOG_URL, DEFAULT_CATALOG);
    }

    static void setCatalogUrl(Context c, String url) {
        p(c).edit().putString(CATALOG_URL, url).apply();
    }

    static String defaultFolder(Catalog.Type type) {
        return type == Catalog.Type.VIDEO ? DEFAULT_VIDEO_FOLDER : DEFAULT_IMAGE_FOLDER;
    }

    /** Where files of {@code type} go. */
    static String folder(Context c, Catalog.Type type) {
        return p(c).getString(type == Catalog.Type.VIDEO ? VIDEO_FOLDER : IMAGE_FOLDER, defaultFolder(type));
    }

    static void setFolder(Context c, Catalog.Type type, String path) {
        p(c).edit().putString(type == Catalog.Type.VIDEO ? VIDEO_FOLDER : IMAGE_FOLDER, path).apply();
    }

    static String oldFolder(Catalog.Type type) {
        return type == Catalog.Type.VIDEO ? OLD_VIDEO_FOLDER : OLD_IMAGE_FOLDER;
    }

    /**
     * Whether the files of {@code type} still have to move from the old default folder to the new one: once per
     * installation, and only when the folder was not set by hand. A folder saved as the old default counts as not set,
     * and goes back to the new default here.
     */
    static boolean oldFolderPending(Context c, Catalog.Type type) {
        SharedPreferences p = p(c);
        if (p.getBoolean(OLD_FOLDERS_MOVED, false)) {
            return false;
        }
        String key = type == Catalog.Type.VIDEO ? VIDEO_FOLDER : IMAGE_FOLDER;
        String saved = p.getString(key, null);
        if (saved == null) {
            return true;
        }
        if (Scoro.normalize(saved).equals(oldFolder(type))) {
            p.edit().remove(key).apply();
            return true;
        }
        return false;
    }

    static void setOldFoldersMoved(Context c) {
        p(c).edit().putBoolean(OLD_FOLDERS_MOVED, true).apply();
    }

    static Catalog.Sort sort(Context c) {
        return Catalog.Sort.NEW.name().equals(p(c).getString(SORT, "")) ? Catalog.Sort.NEW : Catalog.Sort.POPULAR;
    }

    static void setSort(Context c, Catalog.Sort sort) {
        p(c).edit().putString(SORT, sort.name()).apply();
    }

    /** The UUID of this installation for the API (docs/API.md), made on first use. */
    static synchronized String client(Context c) {
        String id = p(c).getString(CLIENT, "");
        if (!Api.isClient(id)) {
            id = java.util.UUID.randomUUID().toString();
            p(c).edit().putString(CLIENT, id).apply();
        }
        return id;
    }

    /** When latest.json last answered, ms; 0 never. */
    static long updateChecked(Context c) {
        return p(c).getLong(UPDATE_CHECKED, 0);
    }

    static void setUpdateChecked(Context c, long ms) {
        p(c).edit().putLong(UPDATE_CHECKED, ms).apply();
    }

    /** latest.json of a newer version and the address it came from, "url\ntext"; "" when there is none. */
    static String updateAvailable(Context c) {
        return p(c).getString(UPDATE_AVAILABLE, "");
    }

    static void setUpdateAvailable(Context c, String value) {
        p(c).edit().putString(UPDATE_AVAILABLE, value).apply();
    }

    static String updateError(Context c) {
        return p(c).getString(UPDATE_ERROR, "");
    }

    static void setUpdateError(Context c, String text) {
        p(c).edit().putString(UPDATE_ERROR, text).apply();
    }

    /** versionCode of the last version that failed its check or install; 0 none. */
    static long updateFailed(Context c) {
        return p(c).getLong(UPDATE_FAILED, 0);
    }

    static void setUpdateFailed(Context c, long versionCode) {
        p(c).edit().putLong(UPDATE_FAILED, versionCode).apply();
    }
}
