package io.github.adyachenko.wallpapers;

import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.util.DisplayMetrics;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.Locale;

/**
 * The look of Scoro UI: its colours by day and by night, its font, frosted panels over the blurred background, and the
 * few widgets of the screens, sized for a finger in a moving car. {@link #setDark} and {@link #loadFonts} come before
 * any view is made; a change of day and night makes the screen anew.
 */
final class Ui {
    /** The colours of one theme, from ScoroColors of Scoro UI 2.5. */
    static final class Palette {
        final int accent;
        final int fill;
        final int fillPressed;
        final int onFill;
        /** Frosted panels and controls, with their thin border. */
        final int glass;
        final int glassPressed;
        final int stroke;
        final int text;
        final int dim;
        /** Text of a control that can do nothing now. */
        final int off;
        /** The solid panel of the card, as the drawer of Scoro UI. */
        final int drawer;
        final int danger;
        final int dangerBg;
        /** Tracks of switches and fields. */
        final int placeholder;
        /** Laid over the blurred background so that text stays readable. */
        final int scrim;
        /** The background when there is no picture to blur. */
        final int[] gradient;
        final int good;
        final int warn;

        Palette(int accent, int fill, int fillPressed, int glass, int glassPressed, int stroke, int text, int dim, int off,
                int drawer, int danger, int dangerBg, int placeholder, int scrim, int[] gradient, int good, int warn) {
            this.accent = accent;
            this.fill = fill;
            this.fillPressed = fillPressed;
            this.onFill = Color.WHITE;
            this.glass = glass;
            this.glassPressed = glassPressed;
            this.stroke = stroke;
            this.text = text;
            this.dim = dim;
            this.off = off;
            this.drawer = drawer;
            this.danger = danger;
            this.dangerBg = dangerBg;
            this.placeholder = placeholder;
            this.scrim = scrim;
            this.gradient = gradient;
            this.good = good;
            this.warn = warn;
        }
    }

    static final Palette NIGHT = new Palette(0xFF7C4DFF, 0xFF346DFF, 0xFF2A58D6, 0x7320232C, 0x8C3A3E4C,
            0x269B87FF, 0xFFF2F2F7, 0x99FFFFFF, 0x52FFFFFF, 0xFF181B20, 0xFFFF5A5F, 0x33FF5A5F, 0x33FFFFFF,
            0x8C0B0A10, new int[] {0xFF14101E, 0xFF3B2A6B, 0xFF6E54C8}, 0xFF5CC98A, 0xFFF0A050);
    static final Palette DAY = new Palette(0xFF6B3FE0, 0xFF346DFF, 0xFF2A58D6, 0x8CF7F7FA, 0xD9FFFFFF,
            0x2E5B4BA8, 0xFF16181F, 0x9916181F, 0x4D16181F, 0xFFF2F2F6, 0xFFD92D33, 0x1FD92D33, 0x1A16181F,
            0x9EF4F4F8, new int[] {0xFFE9E6F5, 0xFFC9C2EC, 0xFF9E93DC}, 0xFF1E9E5A, 0xFFB8620A);

    /** Marks on posters lie over the picture, the same by day and by night. */
    static final int ON_PICTURE = 0x73000000;
    static final int ON_PICTURE_STRONG = 0x8C000000;

    /** Corners: panels, controls, posters. */
    static final float PANEL = 24;
    static final float CONTROL = 16;
    static final float POSTER = 16;
    /** The height of buttons and switches, dp. */
    static final int HEIGHT = 56;

    private static final String TAG = "Wallpapers";

    static Palette colors = NIGHT;
    static boolean dark = true;
    private static Typeface regular = Typeface.create("sans-serif", Typeface.NORMAL);
    private static Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static boolean fontsLoaded;

    enum Kind {
        GLASS,
        PRIMARY,
        DANGER
    }

    private Ui() {
    }

    static void setDark(boolean night) {
        dark = night;
        colors = night ? NIGHT : DAY;
    }

    /**
     * TT Norms Pro of Scoro UI, from the launcher itself (its resources font/regular and font/medium): the font is
     * not ours to ship. Without Scoro UI the system sans-serif stays.
     */
    static void loadFonts(Context c) {
        if (fontsLoaded) {
            return;
        }
        fontsLoaded = true;
        try {
            Resources r = c.createPackageContext(Scoro.PACKAGE, 0).getResources();
            Typeface reg = font(r, "regular");
            Typeface med = font(r, "medium");
            if (reg != null) {
                regular = reg;
            }
            if (med != null) {
                medium = med;
            }
        } catch (PackageManager.NameNotFoundException e) {
            Log.i(TAG, "no Scoro UI: system font");
        }
    }

    private static Typeface font(Resources r, String name) {
        int id = r.getIdentifier(name, "font", Scoro.PACKAGE);
        if (id == 0) {
            return null;
        }
        try {
            return r.getFont(id);
        } catch (RuntimeException e) {
            Log.w(TAG, "font " + name + ": " + e);
            return null;
        }
    }

    /** The width of the screen the sizes are drawn for: the 1920x720 screen of the head unit. */
    private static final int DESIGN_WIDTH = 1920;

    /**
     * The density for sizes in pixels of the 1920x720 screen, scaled by the real width of the screen. The density the
     * system reports is not used: the head unit tells apps 220 dpi for its 160 dpi panel, and everything came out a
     * third bigger than Scoro UI around it.
     */
    static Configuration designDensity(Context c) {
        Display.Mode mode = c.getApplicationContext().getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY).getMode();
        int width = Math.max(mode.getPhysicalWidth(), mode.getPhysicalHeight());
        Configuration over = new Configuration();
        over.densityDpi = Math.round(DisplayMetrics.DENSITY_DEFAULT * width / (float) DESIGN_WIDTH);
        return over;
    }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    /** {@code color} with its alpha times {@code a}. */
    static int alpha(int color, float a) {
        return Math.round((color >>> 24) * a) << 24 | (color & 0xffffff);
    }

    static TextView text(Context c, String s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(regular);
        return t;
    }

    static TextView medium(Context c, String s, float sp, int color) {
        TextView t = text(c, s, sp, color);
        t.setTypeface(medium);
        return t;
    }

    static void setMedium(TextView t, boolean on) {
        t.setTypeface(on ? medium : regular);
    }

    /** A title: 22 sp, as the headings of Scoro UI. */
    static TextView heading(Context c, String s) {
        return medium(c, s, 22, colors.text);
    }

    /** The small dim name of a group of controls. */
    static TextView label(Context c, String s) {
        return medium(c, s, 14, colors.dim);
    }

    static GradientDrawable round(Context c, int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    static GradientDrawable outlined(Context c, int color, int stroke, float radiusDp) {
        GradientDrawable g = round(c, color, radiusDp);
        g.setStroke(Math.max(1, dp(c, 1)), stroke);
        return g;
    }

    /** A frosted panel. */
    static GradientDrawable panel(Context c) {
        return outlined(c, colors.glass, colors.stroke, PANEL);
    }

    /** The solid panel of the card. */
    static GradientDrawable drawer(Context c) {
        return outlined(c, colors.drawer, colors.stroke, PANEL);
    }

    static Drawable pressable(Drawable normal, Drawable pressed) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[] {android.R.attr.state_pressed}, pressed);
        s.addState(new int[] {}, normal);
        return s;
    }

    /** A frosted control that lightens when pressed. */
    static Drawable glass(Context c, float radiusDp) {
        return pressable(outlined(c, colors.glass, colors.stroke, radiusDp),
                outlined(c, colors.glassPressed, colors.stroke, radiusDp));
    }

    static TextView button(Context c, String s, Kind kind) {
        TextView b = medium(c, s, 16, colors.text);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        int pad = dp(c, 18);
        b.setPadding(pad, 0, pad, 0);
        b.setMinHeight(dp(c, HEIGHT));
        b.setClickable(true);
        b.setFocusable(true);
        setKind(c, b, kind);
        return b;
    }

    static void setKind(Context c, TextView b, Kind kind) {
        switch (kind) {
            case PRIMARY:
                b.setTextColor(colors.onFill);
                b.setBackground(pressable(round(c, colors.fill, CONTROL), round(c, colors.fillPressed, CONTROL)));
                break;
            case DANGER:
                b.setTextColor(colors.danger);
                b.setBackground(pressable(round(c, colors.dangerBg, CONTROL),
                        round(c, alpha(colors.danger, 0.32f), CONTROL)));
                break;
            default:
                b.setTextColor(colors.text);
                b.setBackground(glass(c, CONTROL));
                break;
        }
    }

    /** A button of {@code kind}, or, when it can do nothing now, a frosted one with dim text and no reaction. */
    static void setUsable(Context c, TextView b, boolean usable, Kind kind) {
        b.setEnabled(usable);
        setKind(c, b, usable ? kind : Kind.GLASS);
        if (!usable) {
            b.setTextColor(colors.off);
        }
    }

    /** {@code drawable} of res/drawable in {@code color}. */
    static Drawable icon(Context c, int drawable, int color) {
        Drawable d = c.getDrawable(drawable);
        if (d == null) {
            return new ColorDrawable(Color.TRANSPARENT);
        }
        d = d.mutate();
        d.setTint(color);
        return d;
    }

    /** A square frosted button with an icon of res/drawable; the caller sizes it, {@link #HEIGHT} square. */
    static ImageView iconButton(Context c, int drawable, String meaning) {
        ImageView b = new ImageView(c);
        b.setImageDrawable(icon(c, drawable, colors.text));
        b.setScaleType(ImageView.ScaleType.CENTER);
        b.setContentDescription(meaning);
        b.setBackground(glass(c, CONTROL));
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    /** The look of a chosen tag chip, a lit toggle and the chosen part of a switch: a light accent fill and edge. */
    static GradientDrawable chosen(Context c, float radiusDp) {
        return outlined(c, alpha(colors.accent, 0.24f), colors.accent, radiusDp);
    }

    /** A tag chip of {@code heightDp}: chosen ones in the accent, ones that can do nothing now dim. */
    static void setChip(Context c, TextView chip, boolean on, boolean live, float heightDp) {
        float r = heightDp / 2;
        chip.setEnabled(live);
        setMedium(chip, on);
        chip.setTextColor(on || live ? colors.text : colors.off);
        chip.setBackground(on ? chosen(c, r) : live ? glass(c, r)
                : outlined(c, alpha(colors.glass, 0.5f), alpha(colors.stroke, 0.5f), r));
    }

    static TextView chip(Context c, String title, float sp, float heightDp) {
        TextView chip = text(c, title, sp, colors.text);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setMinHeight(dp(c, heightDp));
        int pad = dp(c, heightDp >= 40 ? 16 : 12);
        chip.setPadding(pad, 0, pad, 0);
        setChip(c, chip, false, true, heightDp);
        return chip;
    }

    /** A short note in {@code color} on a pale pill of the same colour, with an optional icon before it. */
    static void setPill(Context c, TextView pill, String text, int color, int drawable) {
        pill.setText(text);
        pill.setTextColor(color);
        pill.setBackground(round(c, alpha(color, 0.2f), 15));
        pill.setCompoundDrawablesWithIntrinsicBounds(drawable == 0 ? null : icon(c, drawable, color), null, null,
                null);
    }

    static TextView pill(Context c) {
        TextView p = medium(c, "", 14, colors.text);
        p.setGravity(Gravity.CENTER_VERTICAL);
        p.setSingleLine(true);
        p.setEllipsize(TextUtils.TruncateAt.END);
        p.setMinHeight(dp(c, 30));
        p.setPadding(dp(c, 12), 0, dp(c, 12), 0);
        p.setCompoundDrawablePadding(dp(c, 6));
        return p;
    }

    /** A small round mark before a status line. */
    static Drawable dot(Context c, int color) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        int s = dp(c, 10);
        g.setSize(s, s);
        return g;
    }

    /** A text field on the track colour of Scoro UI. */
    static void field(Context c, EditText e) {
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        e.setTypeface(regular);
        e.setTextColor(colors.text);
        e.setHintTextColor(colors.dim);
        e.setBackground(outlined(c, colors.placeholder, Color.TRANSPARENT, CONTROL));
        int pad = dp(c, 16);
        e.setPadding(pad, 0, pad, 0);
    }

    /** A thin bar in the fill colour. */
    static ProgressBar bar(Context c) {
        ProgressBar b = new ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal);
        b.setMax(100);
        b.setProgressTintList(ColorStateList.valueOf(colors.fill));
        b.setIndeterminateTintList(ColorStateList.valueOf(colors.fill));
        b.setProgressBackgroundTintList(ColorStateList.valueOf(colors.placeholder));
        return b;
    }

    /** The background of the theme when there is no picture under the panels. */
    static Drawable gradient() {
        return new GradientDrawable(GradientDrawable.Orientation.TL_BR, colors.gradient.clone());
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
