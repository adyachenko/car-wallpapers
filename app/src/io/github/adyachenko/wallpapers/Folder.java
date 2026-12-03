package io.github.adyachenko.wallpapers;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A folder the files go to: one for videos, one for pictures. The app works in it directly when it can create files there; otherwise (a folder
 * of another app under /data) every step goes through su. Blocks: call it off the main thread.
 */
final class Folder {
    private static final long ROOT_TIMEOUT_SEC = 120;

    final File dir;

    Folder(String path) {
        this.dir = new File(path);
    }

    String path(String name) {
        return new File(dir, name).getPath();
    }

    /** Whether the app itself can create files in the folder; creates the folder when it can. */
    boolean writable() {
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return false;
        }
        File probe = new File(dir, ".wallpapers-probe");
        try {
            boolean made = probe.createNewFile() || probe.isFile();
            probe.delete();
            return made;
        } catch (IOException | SecurityException e) {
            return false;
        }
    }

    /**
     * The files of {@code names} ({@link Local#names}) by id. IOException when the folder is unreadable even as root.
     */
    Map<String, Local.Entry> list(Map<String, String> names) throws IOException {
        File[] files = dir.listFiles();
        if (files != null) {
            Map<String, Local.Entry> m = new LinkedHashMap<>();
            for (File f : files) {
                String id = Local.idOf(f.getName(), names);
                if (id != null && f.isFile()) {
                    m.put(id, new Local.Entry(id, f.length(), f.lastModified() / 1000));
                }
            }
            return m;
        }
        if (!dir.exists() && dir.getParentFile() != null && dir.getParentFile().canRead()) {
            return new LinkedHashMap<>();
        }
        Root.Result r = Root.run("cd " + Root.quote(dir.getPath()) + " 2>/dev/null || exit 0; for f in *.mp4 *.jpg "
                + "*.png; do [ -f \"$f\" ] && stat -c '%s %Y %n' \"$f\"; done; exit 0", ROOT_TIMEOUT_SEC);
        if (!r.ok()) {
            throw new IOException("папка недоступна: " + r.error());
        }
        return Local.parseStat(r.out, names);
    }

    /** sha256 of {@code name} in the folder. */
    String sha256(String name) throws IOException {
        File f = new File(dir, name);
        if (f.canRead()) {
            return Hashes.sha256(f);
        }
        Root.Result r = Root.run("sha256sum " + Root.quote(f.getPath()), ROOT_TIMEOUT_SEC);
        String sha = r.out.trim().split("\\s+", 2)[0];
        if (!r.ok() || !sha.matches("[0-9a-f]{64}")) {
            throw new IOException("не удалось прочитать " + name + ": " + r.error());
        }
        return sha;
    }

    void delete(String name) throws IOException {
        File f = new File(dir, name);
        if (f.delete() || !f.exists() && dir.canRead()) {
            return;
        }
        Root.Result r = Root.run("rm -f " + Root.quote(f.getPath()), ROOT_TIMEOUT_SEC);
        if (!r.ok()) {
            throw new IOException("не удалось удалить: " + r.error());
        }
    }

    /**
     * Puts the checked file {@code tmp} into the folder as {@code name}. A file already in the folder is renamed;
     * one elsewhere (the app's cache, when the folder is not the app's) is copied as root, readable by everyone.
     */
    void place(File tmp, String name) throws IOException {
        File dst = new File(dir, name);
        if (dir.equals(tmp.getParentFile())) {
            if (tmp.renameTo(dst)) {
                return;
            }
            dst.delete();
            if (!tmp.renameTo(dst)) {
                throw new IOException("не удалось переименовать файл");
            }
            return;
        }
        String d = Root.quote(dir.getPath());
        String part = Root.quote(new File(dir, "." + name + ".part").getPath());
        Root.Result r = Root.run("mkdir -p " + d + " && cp " + Root.quote(tmp.getPath()) + " " + part
                + " && chmod 644 " + part + " && mv -f " + part + " " + Root.quote(dst.getPath()), ROOT_TIMEOUT_SEC);
        tmp.delete();
        if (!r.ok()) {
            throw new IOException("не удалось записать в папку через root: " + r.error());
        }
    }
}
