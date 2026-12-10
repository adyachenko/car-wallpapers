package io.github.adyachenko.wallpapers;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/** Addresses of the catalog: everything in catalog.json and latest.json is relative to the file itself. */
final class Urls {
    private Urls() {
    }

    /** True for an absolute http(s) address with a host. */
    static boolean isHttp(String url) {
        try {
            URI u = new URI(url);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            return (scheme.equals("http") || scheme.equals("https")) && u.getHost() != null;
        } catch (URISyntaxException | NullPointerException e) {
            return false;
        }
    }

    /**
     * {@code ref} against {@code base}, as a browser would; IllegalArgumentException when either is broken or the
     * result is not http(s).
     */
    static String resolve(String base, String ref) {
        if (ref == null || ref.isEmpty()) {
            throw new IllegalArgumentException("пустой адрес");
        }
        try {
            String out = new URI(base).resolve(new URI(ref)).toString();
            if (!isHttp(out)) {
                throw new IllegalArgumentException("адрес не http(s): " + ref);
            }
            return out;
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("неверный адрес: " + ref);
        }
    }

    /** The site of a catalog: the folder of its catalog.json, as a browser opens it. */
    static String site(String catalogUrl) {
        return resolve(catalogUrl, "./");
    }

    /** Same scheme, host and port. */
    static boolean sameOrigin(String a, String b) {
        try {
            URI x = new URI(a);
            URI y = new URI(b);
            return x.getScheme() != null && x.getScheme().equalsIgnoreCase(y.getScheme())
                    && x.getHost() != null && x.getHost().equalsIgnoreCase(y.getHost())
                    && port(x) == port(y);
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static int port(URI u) {
        if (u.getPort() >= 0) {
            return u.getPort();
        }
        return "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }
}
