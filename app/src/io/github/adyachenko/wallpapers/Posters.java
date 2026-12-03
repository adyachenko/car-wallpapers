package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Posters: downloaded once into the app's cache (keyed by the sha256 of the file, so a new file brings a new poster),
 * decoded with inSampleSize to about the size shown, a few in memory. The head unit has little memory.
 */
final class Posters {
    private static final String TAG = "Wallpapers";
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_FILES = 300;
    private static final String DIR = "posters";

    private static final ExecutorService WORK = Executors.newFixedThreadPool(3);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ConcurrentHashMap<String, Object> FETCHING = new ConcurrentHashMap<>();
    private static final LruCache<String, Bitmap> MEMORY =
            new LruCache<String, Bitmap>((int) Math.min(Runtime.getRuntime().maxMemory() / 8, 24L * 1024 * 1024)) {
                @Override
                protected int sizeOf(String key, Bitmap b) {
                    return b.getByteCount();
                }
            };

    private Posters() {
    }

    /** Shows the poster of {@code item} about {@code width} pixels wide in {@code view}; recycled views are fine. */
    static void show(Context c, ImageView view, Catalog.Item item, int width) {
        String key = item.id + "-" + item.sha256.substring(0, 16) + "@" + width;
        view.setTag(key);
        Bitmap b = MEMORY.get(key);
        if (b != null) {
            view.setImageBitmap(b);
            return;
        }
        view.setImageDrawable(null);
        if (item.poster.isEmpty()) {
            return;
        }
        File dir = new File(c.getCacheDir(), DIR);
        WORK.execute(() -> {
            Bitmap cached = MEMORY.get(key);
            Bitmap loaded = cached != null ? cached : load(dir, item, width);
            if (loaded == null) {
                return;
            }
            MEMORY.put(key, loaded);
            MAIN.post(() -> {
                if (key.equals(view.getTag())) {
                    view.setImageBitmap(loaded);
                }
            });
        });
    }

    private static Bitmap load(File dir, Catalog.Item item, int width) {
        File f = new File(dir, item.id + "-" + item.sha256.substring(0, 16) + ".img");
        // The grid asks for the same poster several times while it lays out: one download, the rest wait for it.
        synchronized (FETCHING.computeIfAbsent(f.getName(), k -> new Object())) {
            if (!fetched(dir, f, item)) {
                return null;
            }
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        if (o.outWidth <= 0) {
            f.delete();
            return null;
        }
        o.inJustDecodeBounds = false;
        o.inSampleSize = sampleSize(o.outWidth, width);
        o.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(f.getPath(), o);
    }

    /** The poster in the disk cache, downloaded unless already there. */
    private static boolean fetched(File dir, File f, Catalog.Item item) {
        if (f.isFile()) {
            return true;
        }
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return false;
            }
            byte[] data = Net.fetch(item.poster, MAX_BYTES);
            File tmp = new File(dir, f.getName() + ".part");
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
            }
            if (!tmp.renameTo(f)) {
                return false;
            }
            trim(dir);
            return true;
        } catch (IOException e) {
            Log.w(TAG, "poster " + item.id + ": " + e);
            return false;
        }
    }

    /** The largest power of two that keeps the decoded width at least {@code want}. */
    static int sampleSize(int have, int want) {
        int s = 1;
        while (want > 0 && have / (s * 2) >= want) {
            s *= 2;
        }
        return s;
    }

    /** Keeps the newest MAX_FILES posters. */
    private static void trim(File dir) {
        File[] files = dir.listFiles();
        if (files == null || files.length <= MAX_FILES) {
            return;
        }
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        for (int i = 0; i < files.length - MAX_FILES; i++) {
            files[i].delete();
        }
    }
}
