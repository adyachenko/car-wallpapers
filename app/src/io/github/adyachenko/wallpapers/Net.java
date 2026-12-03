package io.github.adyachenko.wallpapers;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;

/** HTTP GET with timeouts. Blocks: call it off the main thread. */
final class Net {
    static final int CONNECT_TIMEOUT_MS = 10_000;
    static final int READ_TIMEOUT_MS = 20_000;

    private Net() {
    }

    /** The server answered, but not with the file: unlike other IOExceptions, the network is there. */
    static final class HttpStatus extends IOException {
        private static final long serialVersionUID = 1L;
        final int code;

        HttpStatus(int code) {
            super(code == HttpURLConnection.HTTP_NOT_FOUND ? "нет такого файла на сервере (404)"
                    : "сервер ответил " + code);
            this.code = code;
        }
    }

    /** An open connection with the answer 200; the caller disconnects it. */
    static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(CONNECT_TIMEOUT_MS);
        c.setReadTimeout(READ_TIMEOUT_MS);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "wallpapers-app");
        int code = c.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK) {
            c.disconnect();
            throw new HttpStatus(code);
        }
        return c;
    }

    static byte[] fetch(String url, int maxBytes) throws IOException {
        HttpURLConnection conn = open(url);
        try (InputStream in = conn.getInputStream()) {
            byte[] buf = new byte[maxBytes + 1];
            int total = 0;
            int n;
            while (total < buf.length && (n = in.read(buf, total, buf.length - total)) > 0) {
                total += n;
            }
            if (total > maxBytes) {
                throw new IOException("ответ больше " + maxBytes + " байт");
            }
            return Arrays.copyOf(buf, total);
        } finally {
            conn.disconnect();
        }
    }

    static String message(IOException e) {
        if (e instanceof java.net.UnknownHostException || e instanceof java.net.ConnectException
                || e instanceof java.net.NoRouteToHostException) {
            return "нет связи с сервером";
        }
        if (e instanceof java.net.SocketTimeoutException) {
            return "сервер не ответил вовремя";
        }
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }
}
