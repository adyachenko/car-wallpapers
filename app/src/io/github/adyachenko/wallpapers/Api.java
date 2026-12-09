package io.github.adyachenko.wallpapers;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * The service next to the catalog (docs/API.md): marks of finished downloads, uploads of own wallpapers for review
 * and their statuses. Every address is {@code api/...} relative to catalog.json. The network calls block: call them
 * off the main thread.
 */
final class Api {
    static final long VIDEO_MAX_BYTES = 100L * 1024 * 1024;
    static final long IMAGE_MAX_BYTES = 15L * 1024 * 1024;
    static final double VIDEO_MAX_SECONDS = 300;
    /** A video frame in either orientation: the longer and the shorter side. */
    static final int VIDEO_MAX_SIDE = 1920;
    static final int VIDEO_MAX_SHORT_SIDE = 1080;
    /** A picture: the longer side and the area. */
    static final int IMAGE_MAX_SIDE = 10000;
    static final long IMAGE_MAX_PIXELS = 24_000_000L;
    static final int TITLE_MAX = 60;
    static final int NAME_MAX = 120;
    /** What the service takes, as Content-Type. */
    static final List<String> MIMES = Collections.unmodifiableList(Arrays.asList(
            "video/mp4", "video/quicktime", "image/jpeg", "image/png", "image/webp"));
    /** Sending a big video takes long, and the service hashes and probes it before it answers. */
    private static final int UPLOAD_READ_TIMEOUT_MS = 120_000;
    private static final int ANSWER_MAX_BYTES = 256 * 1024;

    /** The service said no: {@code getMessage()} is its text for a person. */
    static final class Refused extends IOException {
        private static final long serialVersionUID = 1L;
        final int code;

        Refused(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** Sending stopped by {@link Progress#cancelled()}. */
    static final class Cancelled extends IOException {
        private static final long serialVersionUID = 1L;
    }

    interface Progress {
        /** Called from the sending thread. */
        void sent(long done, long total);

        boolean cancelled();
    }

    /** One line of {@code GET /api/uploads}. */
    static final class Upload {
        final String id;
        final String title;
        final String type;
        final String status;
        final String reason;
        final String item;
        final String created;

        Upload(String id, String title, String type, String status, String reason, String item, String created) {
            this.id = id;
            this.title = title;
            this.type = type;
            this.status = status;
            this.reason = reason;
            this.item = item;
            this.created = created;
        }

        /** "на проверке", "отклонено: причина"… */
        String statusText() {
            switch (status) {
                case "pending":
                    return "на проверке";
                case "processing":
                    return "перекодируется";
                case "approved":
                    return "в каталоге";
                case "rejected":
                    return reason.isEmpty() ? "отклонено" : "отклонено: " + reason;
                case "failed":
                    return "ошибка обработки";
                default:
                    return status;
            }
        }
    }

    private Api() {
    }

    static boolean isClient(String s) {
        return s != null && s.matches("[0-9a-f-]{36}");
    }

    /** {@code api/<path>} next to the catalog. */
    static String url(String catalogUrl, String path) {
        return Urls.resolve(catalogUrl, "api/" + path);
    }

    static String uploadsUrl(String catalogUrl, String client) {
        return url(catalogUrl, "uploads?client=" + encode(client));
    }

    /** {@code POST /api/uploads} with its query; {@code tags} may be empty. */
    static String uploadUrl(String catalogUrl, String client, String title, List<String> tags, String name) {
        StringBuilder q = new StringBuilder("uploads?client=").append(encode(client))
                .append("&title=").append(encode(title));
        if (!tags.isEmpty()) {
            q.append("&tags=").append(encode(String.join(",", tags)));
        }
        if (!name.isEmpty()) {
            q.append("&name=").append(encode(name.codePointCount(0, name.length()) > NAME_MAX
                    ? name.substring(0, name.offsetByCodePoints(0, NAME_MAX)) : name));
        }
        return url(catalogUrl, q.toString());
    }

    /** UTF-8, a space as {@code %20}. */
    static String encode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Null when the title fits, else what is wrong. */
    static String titleProblem(String title) {
        String t = title.trim();
        if (t.isEmpty()) {
            return "Введите название";
        }
        if (t.codePointCount(0, t.length()) > TITLE_MAX) {
            return "Название длиннее " + TITLE_MAX + " символов";
        }
        return null;
    }

    /**
     * Why the service will not take a file of {@code mime}, {@code size} bytes, {@code seconds} long and
     * {@code width}×{@code height} (0 when unknown, seconds of a picture too), in Russian; empty when it will.
     */
    static List<String> problems(String mime, long size, double seconds, int width, int height) {
        List<String> out = new ArrayList<>();
        if (!MIMES.contains(mime)) {
            out.add("Формат " + (mime.isEmpty() ? "файла" : mime)
                    + " не принимается: нужно видео mp4/mov или картинка jpeg/png/webp");
            return out;
        }
        boolean video = mime.startsWith("video/");
        long max = video ? VIDEO_MAX_BYTES : IMAGE_MAX_BYTES;
        if (size > max) {
            out.add("Файл больше " + max / 1024 / 1024 + " МБ");
        }
        if (video && seconds > VIDEO_MAX_SECONDS) {
            out.add("Видео длиннее " + (int) (VIDEO_MAX_SECONDS / 60) + " мин: сервер не примет, обрежьте ролик");
        }
        boolean big = video
                ? Math.max(width, height) > VIDEO_MAX_SIDE || Math.min(width, height) > VIDEO_MAX_SHORT_SIDE
                : Math.max(width, height) > IMAGE_MAX_SIDE || (long) width * height > IMAGE_MAX_PIXELS;
        if (big) {
            out.add("Кадр " + width + "×" + height + " больше, чем принимает сервер: "
                    + (video ? "видео до " + VIDEO_MAX_SIDE + "×" + VIDEO_MAX_SHORT_SIDE + " в любой ориентации"
                            : "до 10000 по стороне и до 24 Мп"));
        }
        return out;
    }

    static List<Upload> parseUploads(String text) {
        List<Upload> out = new ArrayList<>();
        for (Object v : Json.list(Json.object(text), "uploads")) {
            if (!(v instanceof Map)) {
                continue;
            }
            Map<String, Object> o = Json.asMap(v);
            String id = Json.str(o, "id");
            if (id.isEmpty()) {
                continue;
            }
            out.add(new Upload(id, Json.str(o, "title"), Json.str(o, "type"), Json.str(o, "status"),
                    Json.str(o, "reason").trim(), Json.str(o, "item"), Json.str(o, "created")));
        }
        return out;
    }

    /** The text of an error answer: its {@code message}, else a word about the code. */
    static String errorMessage(int code, String body) {
        try {
            String m = Json.str(Json.object(body), "message").trim();
            if (!m.isEmpty()) {
                return m;
            }
        } catch (IllegalArgumentException e) {
            // not JSON: an error page of nginx
        }
        switch (code) {
            case 404:
                return "на сервере нет загрузок (404)";
            case 413:
                return "файл слишком большой";
            case 429:
                return "сервер занят или загрузок слишком много, попробуйте позже";
            default:
                return "сервер ответил " + code;
        }
    }

    /** "4 декабря 09:00" in {@code zone} for "2026-12-04T09:00:00Z"; the text as is when it does not parse. */
    static String when(String iso, TimeZone zone) {
        SimpleDateFormat in = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
        in.setTimeZone(TimeZone.getTimeZone("UTC"));
        try {
            Date d = in.parse(iso);
            SimpleDateFormat out = new SimpleDateFormat("d MMMM HH:mm", new Locale("ru"));
            out.setTimeZone(zone);
            return out.format(d);
        } catch (ParseException e) {
            return iso;
        }
    }

    // ---- network ----

    /**
     * {@code POST /api/downloads}: one more full download of {@code id}. Tried twice: right after a download the
     * connection pool may hand out a connection the server has already closed, and a POST is not retried for us.
     */
    static void reportDownload(String catalogUrl, String id, String client) throws IOException {
        try {
            postDownload(catalogUrl, id, client);
        } catch (Refused e) {
            throw e;
        } catch (IOException e) {
            postDownload(catalogUrl, id, client);
        }
    }

    private static void postDownload(String catalogUrl, String id, String client) throws IOException {
        byte[] body = ("{\"id\":\"" + id + "\",\"client\":\"" + client + "\"}").getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = connect(url(catalogUrl, "downloads"), "POST");
        try {
            c.setRequestProperty("Content-Type", "application/json");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = c.getOutputStream()) {
                out.write(body);
            }
            int code = c.getResponseCode();
            if (code / 100 != 2) {
                throw new Refused(code, errorMessage(code, answer(c, code)));
            }
        } finally {
            c.disconnect();
        }
    }

    static List<Upload> uploads(String catalogUrl, String client) throws IOException {
        HttpURLConnection c = connect(uploadsUrl(catalogUrl, client), "GET");
        try {
            int code = c.getResponseCode();
            String text = answer(c, code);
            if (code != HttpURLConnection.HTTP_OK) {
                throw new Refused(code, errorMessage(code, text));
            }
            try {
                return parseUploads(text);
            } catch (IllegalArgumentException e) {
                throw new IOException("ответ сервера не читается: " + e.getMessage());
            }
        } finally {
            c.disconnect();
        }
    }

    /**
     * Sends {@code size} bytes of {@code in} to {@code url} ({@link #uploadUrl}); the id of the upload. {@link Refused}
     * with the service's text when it says no, {@link Cancelled} when {@code p} stops it.
     */
    static String upload(String url, String mime, InputStream in, long size, Progress p) throws IOException {
        HttpURLConnection c = connect(url, "POST");
        c.setReadTimeout(UPLOAD_READ_TIMEOUT_MS);
        try {
            c.setRequestProperty("Content-Type", mime);
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(size);
            try {
                send(c, in, size, p);
            } catch (Cancelled e) {
                throw e;
            } catch (IOException e) {
                // The service may refuse early (413, 429) and close the connection while the file is still going.
                int code;
                try {
                    code = c.getResponseCode();
                } catch (IOException none) {
                    throw e;
                }
                if (code / 100 == 2) {
                    throw e;
                }
                throw new Refused(code, errorMessage(code, answer(c, code)));
            }
            int code = c.getResponseCode();
            String text = answer(c, code);
            if (code / 100 != 2) {
                throw new Refused(code, errorMessage(code, text));
            }
            try {
                return Json.str(Json.object(text), "id");
            } catch (IllegalArgumentException e) {
                return "";
            }
        } finally {
            c.disconnect();
        }
    }

    private static void send(HttpURLConnection c, InputStream in, long size, Progress p) throws IOException {
        try (OutputStream out = c.getOutputStream()) {
            byte[] buf = new byte[64 * 1024];
            long done = 0;
            int n;
            while (done < size && (n = in.read(buf, 0, (int) Math.min(buf.length, size - done))) > 0) {
                if (p.cancelled()) {
                    throw new Cancelled();
                }
                out.write(buf, 0, n);
                done += n;
                p.sent(done, size);
            }
            if (done != size) {
                throw new IOException("файл короче, чем ожидалось: он изменился во время отправки?");
            }
        }
    }

    private static HttpURLConnection connect(String url, String method) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(Net.CONNECT_TIMEOUT_MS);
        c.setReadTimeout(Net.READ_TIMEOUT_MS);
        c.setRequestMethod(method);
        c.setRequestProperty("User-Agent", "wallpapers-app");
        c.setRequestProperty("Accept", "application/json");
        return c;
    }

    /** The body of the answer, of an error too; "" when there is none. */
    private static String answer(HttpURLConnection c, int code) throws IOException {
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) {
            return "";
        }
        try (InputStream s = in) {
            byte[] buf = new byte[ANSWER_MAX_BYTES];
            int total = 0;
            int n;
            while (total < buf.length && (n = s.read(buf, total, buf.length - total)) > 0) {
                total += n;
            }
            return new String(buf, 0, total, StandardCharsets.UTF_8);
        }
    }
}
