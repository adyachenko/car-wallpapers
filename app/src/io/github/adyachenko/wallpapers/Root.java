package io.github.adyachenko.wallpapers;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/** One shell command as root through su. Blocks: call it off the main thread. */
final class Root {
    /** su is missing or refused to start. */
    static final int NO_SU = -1;
    /** The command did not finish in time and was killed. */
    static final int TIMED_OUT = -2;

    static final class Result {
        final int exit;
        /** stdout and stderr together. */
        final String out;

        Result(int exit, String out) {
            this.exit = exit;
            this.out = out;
        }

        boolean ok() {
            return exit == 0;
        }

        /** What went wrong, for the screen. */
        String error() {
            if (exit == NO_SU) {
                return "нет root (su): " + out.trim();
            }
            if (exit == TIMED_OUT) {
                return "команда root не завершилась вовремя";
            }
            String o = out.trim();
            return o.isEmpty() ? "код " + exit : o;
        }
    }

    private Root() {
    }

    /** {@code s} as one shell word. */
    static String quote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    static Result run(String command, long timeoutSec) {
        Process p;
        try {
            p = new ProcessBuilder("su", "-c", command).redirectErrorStream(true).start();
        } catch (IOException e) {
            return new Result(NO_SU, e.getMessage() == null ? "" : e.getMessage());
        }
        try {
            p.getOutputStream().close();
            // Listing and sha256sum print little; reading it all before waitFor cannot block on a full pipe for long.
            String out = read(p.getInputStream());
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new Result(TIMED_OUT, out);
            }
            return new Result(p.exitValue(), out);
        } catch (IOException e) {
            p.destroyForcibly();
            return new Result(NO_SU, String.valueOf(e.getMessage()));
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            return new Result(TIMED_OUT, "прервано");
        }
    }

    static String read(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) > 0) {
            buf.write(chunk, 0, n);
        }
        return buf.toString("UTF-8");
    }
}
