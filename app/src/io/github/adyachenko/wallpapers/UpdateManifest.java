package io.github.adyachenko.wallpapers;

import java.util.Map;

/**
 * app/latest.json next to the catalog (docs/CATALOG.md): which version, where its APK is and how to check it.
 * {@code url} is relative to latest.json and must stay on the same server. Accepted only as below; anything else
 * is an error and no update.
 */
final class UpdateManifest {
    static final int FORMAT = 1;
    static final String PATH = "app/latest.json";
    static final long MAX_SIZE = 32L * 1024 * 1024;

    final long versionCode;
    final String versionName;
    /** Absolute. */
    final String url;
    final long size;
    /** 64 hex digits, lower case. */
    final String sha256;
    /** "Что нового": plain text; "" without it. */
    final String notes;

    private UpdateManifest(long versionCode, String versionName, String url, long size, String sha256, String notes) {
        this.versionCode = versionCode;
        this.versionName = versionName;
        this.url = url;
        this.size = size;
        this.sha256 = sha256;
        this.notes = notes;
    }

    /** latest.json of the catalog at {@code catalogUrl}. */
    static String latestUrl(String catalogUrl) {
        return Urls.resolve(catalogUrl, PATH);
    }

    /**
     * The manifest read from {@code text} downloaded from {@code latestUrl}, or IllegalArgumentException saying in
     * Russian what is wrong (the screen shows it).
     */
    static UpdateManifest parse(String text, String latestUrl) {
        Map<String, Object> o;
        try {
            o = Json.object(text);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("latest.json не читается");
        }
        long format = Json.integer(o, "format", 0);
        if (format != FORMAT) {
            throw new IllegalArgumentException("latest.json формата " + format + ", приложение понимает " + FORMAT);
        }
        long code = Json.integer(o, "versionCode", 0);
        if (code <= 0) {
            throw new IllegalArgumentException("в latest.json нет versionCode");
        }
        String name = Json.str(o, "versionName");
        // Part of a file name in files/update/: nothing that leaves the directory.
        if (!name.matches("[0-9A-Za-z][0-9A-Za-z._-]{0,39}")) {
            throw new IllegalArgumentException("в latest.json неверный versionName");
        }
        String url;
        try {
            url = Urls.resolve(latestUrl, Json.str(o, "url"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("в latest.json неверный url");
        }
        if (!Urls.sameOrigin(url, latestUrl)) {
            throw new IllegalArgumentException("APK в latest.json с другого сервера");
        }
        long size = Json.integer(o, "size", 0);
        if (size < 1 || size > MAX_SIZE) {
            throw new IllegalArgumentException("в latest.json неверный размер APK: " + size);
        }
        String sha = Json.str(o, "sha256");
        if (!sha.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("в latest.json неверный sha256");
        }
        return new UpdateManifest(code, name, url, size, sha, Json.str(o, "notes").trim());
    }

    boolean newerThan(long installedCode) {
        return versionCode > installedCode;
    }

    /** The APK in files/update/. */
    String fileName() {
        return "wallpapers-" + versionName + ".apk";
    }
}
