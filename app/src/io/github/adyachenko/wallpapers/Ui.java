package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.TextView;

import java.util.Locale;

/** Colours and the few widgets of the screen, sized for a finger in a moving car. */
final class Ui {
    static final int BG = Color.rgb(0x12, 0x17, 0x1f);
    static final int CARD = Color.rgb(0x1e, 0x26, 0x33);
    static final int CARD_PRESSED = Color.rgb(0x2c, 0x37, 0x48);
    static final int ACCENT = Color.rgb(0xe8, 0xc6, 0x6a);
    static final int ON_ACCENT = Color.rgb(0x1a, 0x1a, 0x1a);
    static final int TEXT = Color.rgb(0xec, 0xee, 0xf2);
    static final int MUTED = Color.rgb(0x9a, 0xa3, 0xb2);
    static final int DIM = Color.rgb(0x55, 0x5d, 0x6a);
    static final int GOOD = Color.rgb(0x5c, 0xc9, 0x8a);
    static final int WARN = Color.rgb(0xf0, 0xa0, 0x50);
    static final int BANNER = Color.rgb(0x4a, 0x3a, 0x1e);

    private Ui() {
    }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static TextView text(Context c, String s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        return t;
    }

    static TextView heading(Context c, String s) {
        TextView t = text(c, s, 24, TEXT);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    static GradientDrawable round(Context c, int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    static Drawable pressable(Context c, int color, int pressed, float radiusDp) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[] {android.R.attr.state_pressed}, round(c, pressed, radiusDp));
        s.addState(new int[] {}, round(c, color, radiusDp));
        return s;
    }

    /** A flat button: {@code primary} in the accent colour. */
    static TextView button(Context c, String s, boolean primary) {
        TextView b = text(c, s, 20, primary ? ON_ACCENT : TEXT);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        int pad = dp(c, 24);
        b.setPadding(pad, 0, pad, 0);
        b.setMinHeight(dp(c, 64));
        b.setMinWidth(dp(c, 140));
        b.setBackground(primary ? pressable(c, ACCENT, Color.rgb(0xc9, 0xa8, 0x50), 12)
                : pressable(c, CARD, CARD_PRESSED, 12));
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    static void setPrimary(Context c, TextView b, boolean primary) {
        b.setTextColor(primary ? ON_ACCENT : TEXT);
        b.setBackground(primary ? pressable(c, ACCENT, Color.rgb(0xc9, 0xa8, 0x50), 12)
                : pressable(c, CARD, CARD_PRESSED, 12));
    }

    /** A thin horizontal bar in the accent colour. */
    static android.widget.ProgressBar bar(Context c) {
        android.widget.ProgressBar b = new android.widget.ProgressBar(c, null,
                android.R.attr.progressBarStyleHorizontal);
        b.setMax(100);
        b.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        b.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        b.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(0x40, 0x48, 0x58)));
        return b;
    }

    static ColorDrawable color(int c) {
        return new ColorDrawable(c);
    }

    /** "2,7 МБ". */
    static String size(long bytes) {
        if (bytes < 1024 * 1024) {
            return String.format(new Locale("ru"), "%d КБ", Math.max(1, bytes / 1024));
        }
        return String.format(new Locale("ru"), "%.1f МБ", bytes / 1024.0 / 1024.0);
    }

    /** "20 с", "1 мин 05 с". */
    static String duration(double sec) {
        long s = Math.round(sec);
        if (s < 60) {
            return s + " с";
        }
        return String.format(Locale.ROOT, "%d мин %02d с", s / 60, s % 60);
    }
}
