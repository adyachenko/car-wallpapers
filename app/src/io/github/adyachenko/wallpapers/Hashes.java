package io.github.adyachenko.wallpapers;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** SHA-256 and the size check of downloaded files. */
final class Hashes {
    private Hashes() {
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hex(byte[] b) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            out[2 * i] = digits[(b[i] >> 4) & 0xf];
            out[2 * i + 1] = digits[b[i] & 0xf];
        }
        return new String(out);
    }

    static String sha256(InputStream in) throws IOException {
        MessageDigest d = sha256();
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            d.update(buf, 0, n);
        }
        return hex(d.digest());
    }

    static String sha256(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return sha256(in);
        }
    }

    /** Null when {@code size} bytes with digest {@code sha} are what is expected, else what is wrong, in Russian. */
    static String mismatch(long size, String sha, long wantSize, String wantSha) {
        if (size != wantSize) {
            return "размер " + size + " байт вместо " + wantSize;
        }
        if (!wantSha.equals(sha)) {
            return "sha256 не совпадает";
        }
        return null;
    }

    /** {@link #mismatch} for a file on disk. */
    static String check(File f, long wantSize, String wantSha) throws IOException {
        if (f.length() != wantSize) {
            return mismatch(f.length(), "", wantSize, wantSha);
        }
        return mismatch(f.length(), sha256(f), wantSize, wantSha);
    }
}
