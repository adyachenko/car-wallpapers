package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.media.MediaMetadataRetriever;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.View;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The background of Scoro UI blurred under the panels, as if the app lay over the home screen: a frame of its video,
 * its picture, or a picture of the launcher itself; the gradient of the theme when there is none to read (the "own
 * picture" of Scoro UI lies in its private folder). Made small and blurred once per background and kept on disk: a
 * frame of a video takes a hardware decoder the launcher is playing the same video with.
 */
final class Backdrop {
    private static final String TAG = "Wallpapers";
    /** The width of the blurred picture; the views stretch it to the window. */
    private static final int WIDTH = 192;
    private static final int RADIUS = 4;
    private static final int PASSES = 3;
    /** A video frame at 1 s, as Scoro UI takes its previews. */
    private static final long FRAME_US = 1_000_000;
    private static final String FILE = "backdrop.png";
    private static final String KEY_FILE = "backdrop.key";

    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** What the blurred picture was made of, and the picture: kept while the process lives, across screens. */
    private static String madeOf;
    private static Bitmap blurred;

    private final Context c;
    private final List<View> views = new ArrayList<>();
    /** {@link #blurred} with the scrim of the theme laid in. */
    private Bitmap shown;

    Backdrop(Context c) {
        this.c = c;
    }

    /** Gives {@code v} the background now and on every change. */
    void attach(View v) {
        views.add(v);
        v.setBackground(drawable());
    }

    Drawable drawable() {
        if (blurred == null) {
            return Ui.gradient();
        }
        if (shown == null) {
            int w = blurred.getWidth();
            int h = blurred.getHeight();
            int[] px = new int[w * h];
            blurred.getPixels(px, 0, w, 0, 0, w, h);
            Blur.over(px, Ui.colors.scrim);
            shown = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
        }
        BitmapDrawable d = new BitmapDrawable(c.getResources(), shown);
        d.setFilterBitmap(true);
        return d;
    }

    /** Reads the background of Scoro UI and, when it changed, blurs it anew. */
    void update() {
        Context app = c.getApplicationContext();
        DisplayMetrics m = app.getResources().getDisplayMetrics();
        float aspect = m.heightPixels > 0 ? (float) m.widthPixels / m.heightPixels : 1760f / 670;
        WORK.execute(() -> {
            String value = Scoro.current(app);
            String key = key(app, value);
            if (key.equals(madeOf)) {
                return;
            }
            Bitmap b = load(app, key);
            if (b == null) {
                b = make(app, value, aspect);
                save(app, key, b);
            }
            Bitmap made = b;
            MAIN.post(() -> {
                madeOf = key;
                blurred = made;
                shown = null;
                for (View v : views) {
                    v.setBackground(drawable());
                }
            });
        });
    }

    /** The background and the version of its file: a new file under the same name is blurred anew. */
    private static String key(Context c, String value) {
        File f = Scoro.file(value);
        if (f != null) {
            return value + "|" + f.lastModified() + "|" + f.length();
        }
        if (Scoro.builtIn(value)) {
            try {
                return value + "|" + c.getPackageManager().getPackageInfo(Scoro.PACKAGE, 0).lastUpdateTime;
            } catch (PackageManager.NameNotFoundException e) {
                return "none";
            }
        }
        return "none";
    }

    private static Bitmap make(Context c, String value, float aspect) {
        Bitmap src = null;
        try {
            File f = Scoro.file(value);
            if (f != null && value.startsWith("video:")) {
                src = frame(f);
            } else if (f != null) {
                src = picture(f);
            } else if (Scoro.builtIn(value)) {
                src = ownPicture(c, value);
            }
        } catch (RuntimeException | OutOfMemoryError e) {
            Log.w(TAG, "backdrop " + value + ": " + e);
        }
        return src == null ? null : blur(src, aspect);
    }

    private static Bitmap frame(File f) {
        if (!f.canRead()) {
            return null;
        }
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(f.getPath());
            return r.getScaledFrameAtTime(FRAME_US, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, WIDTH * 2, WIDTH * 2);
        } finally {
            try {
                r.release();
            } catch (IOException e) {
                Log.i(TAG, "frame retriever: " + e);
            }
        }
    }

    private static Bitmap picture(File f) {
        if (!f.canRead()) {
            return null;
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        if (o.outWidth <= 0) {
            return null;
        }
        o.inJustDecodeBounds = false;
        o.inSampleSize = Posters.sampleSize(o.outWidth, WIDTH * 2);
        return BitmapFactory.decodeFile(f.getPath(), o);
    }

    /** {@code wallpaper}, {@code wp1}…: drawables of the launcher, read through its resources. */
    private static Bitmap ownPicture(Context c, String name) {
        Resources r;
        try {
            r = c.createPackageContext(Scoro.PACKAGE, 0).getResources();
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
        int id = r.getIdentifier(name, "drawable", Scoro.PACKAGE);
        if (id == 0) {
            return null;
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeResource(r, id, o);
        if (o.outWidth <= 0) {
            return null;
        }
        o.inJustDecodeBounds = false;
        o.inSampleSize = Posters.sampleSize(o.outWidth, WIDTH * 2);
        return BitmapFactory.decodeResource(r, id, o);
    }

    /** The middle of {@code src} in the window's proportions, {@link #WIDTH} wide and blurred. */
    private static Bitmap blur(Bitmap src, float aspect) {
        int sw = src.getWidth();
        int sh = src.getHeight();
        int cw = sw;
        int ch = Math.round(sw / aspect);
        if (ch > sh) {
            ch = sh;
            cw = Math.round(sh * aspect);
        }
        Bitmap crop = Bitmap.createBitmap(src, (sw - cw) / 2, (sh - ch) / 2, cw, ch);
        int w = WIDTH;
        int h = Math.max(1, Math.round(WIDTH / aspect));
        Bitmap small = Bitmap.createScaledBitmap(crop, w, h, true);
        int[] px = new int[w * h];
        small.getPixels(px, 0, w, 0, 0, w, h);
        if (Blur.blank(px)) {
            // a decoder that failed gives a black frame: the gradient looks better than a black panel
            return null;
        }
        Blur.blur(px, w, h, RADIUS, PASSES);
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
    }

    private static Bitmap load(Context c, String key) {
        File dir = c.getCacheDir();
        File keyFile = new File(dir, KEY_FILE);
        File png = new File(dir, FILE);
        try {
            if (!keyFile.isFile() || !new String(Files.readAllBytes(keyFile.toPath()), StandardCharsets.UTF_8)
                    .equals(key)) {
                return null;
            }
        } catch (IOException e) {
            return null;
        }
        if (key.equals("none")) {
            return null;
        }
        return png.isFile() ? BitmapFactory.decodeFile(png.getPath()) : null;
    }

    private static void save(Context c, String key, Bitmap b) {
        File dir = c.getCacheDir();
        File png = new File(dir, FILE);
        try {
            if (b != null) {
                File tmp = new File(dir, FILE + ".tmp");
                try (OutputStream out = new FileOutputStream(tmp)) {
                    b.compress(Bitmap.CompressFormat.PNG, 100, out);
                }
                if (!tmp.renameTo(png)) {
                    throw new IOException("rename " + tmp);
                }
            } else if (png.exists() && !png.delete()) {
                Log.i(TAG, "backdrop: " + png + " stays");
            }
            Files.write(new File(dir, KEY_FILE).toPath(), key.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "backdrop cache: " + e);
        }
    }
}
