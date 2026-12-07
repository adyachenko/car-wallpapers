package io.github.adyachenko.wallpapers;

/** The pixels of the frosted background: a box blur and a translucent colour laid over, on ARGB ints. */
final class Blur {
    private Blur() {
    }

    /**
     * {@code px} ({@code w}x{@code h}) blurred in place by {@code passes} box blurs of {@code radius} each way; three
     * passes come close to a Gaussian. The edges repeat their last pixel.
     */
    static void blur(int[] px, int w, int h, int radius, int passes) {
        if (radius < 1 || w < 1 || h < 1) {
            return;
        }
        int[] tmp = new int[px.length];
        for (int p = 0; p < passes; p++) {
            pass(px, tmp, w, h, radius, 1, w);
            pass(tmp, px, h, w, radius, w, 1);
        }
    }

    /**
     * One blur along lines of {@code len} pixels {@code step} apart; there are {@code lines} lines, {@code next}
     * apart. Reads {@code in}, writes {@code out}.
     */
    private static void pass(int[] in, int[] out, int len, int lines, int radius, int step, int next) {
        int size = radius * 2 + 1;
        for (int line = 0; line < lines; line++) {
            int base = line * next;
            int a = 0;
            int r = 0;
            int g = 0;
            int b = 0;
            for (int i = -radius; i <= radius; i++) {
                int c = in[base + clamp(i, len) * step];
                a += c >>> 24;
                r += (c >> 16) & 0xff;
                g += (c >> 8) & 0xff;
                b += c & 0xff;
            }
            for (int i = 0; i < len; i++) {
                out[base + i * step] = (a / size) << 24 | (r / size) << 16 | (g / size) << 8 | b / size;
                int gone = in[base + clamp(i - radius, len) * step];
                int come = in[base + clamp(i + radius + 1, len) * step];
                a += (come >>> 24) - (gone >>> 24);
                r += ((come >> 16) & 0xff) - ((gone >> 16) & 0xff);
                g += ((come >> 8) & 0xff) - ((gone >> 8) & 0xff);
                b += (come & 0xff) - (gone & 0xff);
            }
        }
    }

    private static int clamp(int i, int len) {
        return i < 0 ? 0 : i >= len ? len - 1 : i;
    }

    /** Whether every pixel is black or nearly so: what a decoder gives when it fails to give a frame. */
    static boolean blank(int[] px) {
        for (int p : px) {
            if (((p >> 16) & 0xff) > 6 || ((p >> 8) & 0xff) > 6 || (p & 0xff) > 6) {
                return false;
            }
        }
        return true;
    }

    /** {@code color} (with its alpha) laid over every pixel of {@code px}, which come out opaque. */
    static void over(int[] px, int color) {
        int ca = color >>> 24;
        int cr = (color >> 16) & 0xff;
        int cg = (color >> 8) & 0xff;
        int cb = color & 0xff;
        for (int i = 0; i < px.length; i++) {
            int p = px[i];
            int r = (cr * ca + ((p >> 16) & 0xff) * (255 - ca)) / 255;
            int g = (cg * ca + ((p >> 8) & 0xff) * (255 - ca)) / 255;
            int b = (cb * ca + (p & 0xff) * (255 - ca)) / 255;
            px[i] = 0xff000000 | r << 16 | g << 8 | b;
        }
    }
}
