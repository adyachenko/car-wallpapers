package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * catalog.json from the server, and the last good answer in the app's files: without the network the screen shows
 * that one with a note. Blocks: call it off the main thread.
 */
final class CatalogStore {
    private static final String TAG = "Wallpapers";
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final String TEXT = "catalog.json";
    /** The address the saved catalog came from: its relative paths resolve against it. */
    private static final String URL = "catalog.url";

    static final class Result {
        /** Null when there is nothing to show. */
        final Catalog catalog;
        /** "" when the catalog is fresh, else what the banner says. */
        final String problem;
        /** The server has a catalog this version cannot read. */
        final boolean tooNew;

        Result(Catalog catalog, String problem, boolean tooNew) {
            this.catalog = catalog;
            this.problem = problem;
            this.tooNew = tooNew;
        }
    }

    private CatalogStore() {
    }

    static Result load(Context c) {
        String url = Prefs.catalogUrl(c);
        try {
            String text = new String(Net.fetch(url, MAX_BYTES), StandardCharsets.UTF_8);
            Catalog catalog = Catalog.parse(text, url);
            save(c, url, text);
            return new Result(catalog, "", false);
        } catch (Catalog.TooNew e) {
            return fallback(c, "Каталог на сервере новее приложения — обновите приложение в настройках", true);
        } catch (IllegalArgumentException e) {
            return fallback(c, "Каталог на сервере не читается (" + e.getMessage() + ")", false);
        } catch (Net.HttpStatus e) {
            return fallback(c, "Каталог не загрузился: " + e.getMessage(), false);
        } catch (IOException e) {
            Log.w(TAG, "catalog " + url + ": " + e);
            return fallback(c, "Нет связи с сервером каталога", false);
        }
    }

    /** The saved catalog, or null. */
    static Catalog cached(Context c) {
        try {
            String url = read(new File(c.getFilesDir(), URL)).trim();
            return Catalog.parse(read(new File(c.getFilesDir(), TEXT)), url);
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    private static Result fallback(Context c, String why, boolean tooNew) {
        Catalog cached = cached(c);
        if (cached == null) {
            return new Result(null, why + " — сохранённого каталога нет", tooNew);
        }
        String when = new SimpleDateFormat("d MMMM HH:mm", new Locale("ru"))
                .format(new Date(new File(c.getFilesDir(), TEXT).lastModified()));
        return new Result(cached, why + " — показан каталог, сохранённый " + when, tooNew);
    }

    private static void save(Context c, String url, String text) {
        try {
            write(new File(c.getFilesDir(), TEXT), text);
            write(new File(c.getFilesDir(), URL), url);
        } catch (IOException e) {
            Log.w(TAG, "saving the catalog: " + e);
        }
    }

    static String read(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return Root.read(in);
        }
    }

    /** Through a temporary file, so that a crash leaves the old copy whole. */
    static void write(File f, String text) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(f)) {
            throw new IOException("не удалось сохранить " + f.getName());
        }
    }
}
