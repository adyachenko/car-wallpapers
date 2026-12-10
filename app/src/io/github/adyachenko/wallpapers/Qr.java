package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.widget.ImageView;

import io.nayuki.qrcodegen.QrCode;

/**
 * The QR code of the catalog site, for a phone camera: there the catalog is browsed and wallpapers are uploaded. Black
 * on white whatever the theme, with the quiet zone of the standard, drawn one pixel per module and scaled without
 * smoothing.
 */
final class Qr {
    private static final int QUIET = 4;

    private Qr() {
    }

    /** The site of the catalog in the settings; the address itself when it is broken. */
    static String site(Context c) {
        String catalog = Prefs.catalogUrl(c);
        try {
            return Urls.site(catalog);
        } catch (IllegalArgumentException e) {
            return catalog;
        }
    }

    /** {@code site} without the scheme and the closing slash, to print under the code. */
    static String shown(String site) {
        String s = site.replaceFirst("^[a-zA-Z]+://", "");
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    static Bitmap bitmap(String text) {
        QrCode q = QrCode.encodeText(text, QrCode.Ecc.MEDIUM);
        int n = q.size + 2 * QUIET;
        int[] px = new int[n * n];
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                px[y * n + x] = q.getModule(x - QUIET, y - QUIET) ? Color.BLACK : Color.WHITE;
            }
        }
        return Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888);
    }

    /** A square view of the code of {@code text}; the caller sizes it. */
    static ImageView view(Context c, String text) {
        ImageView v = new ImageView(c);
        BitmapDrawable d = new BitmapDrawable(c.getResources(), bitmap(text));
        d.setFilterBitmap(false);
        d.setAntiAlias(false);
        v.setImageDrawable(d);
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        v.setBackground(Ui.round(c, Color.WHITE, 12));
        v.setContentDescription("QR-код сайта каталога: " + text);
        return v;
    }
}
