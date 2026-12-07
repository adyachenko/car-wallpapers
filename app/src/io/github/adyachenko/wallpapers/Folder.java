package io.github.adyachenko.wallpapers;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
     * Whether the folder surely is not there: it does not exist, and the nearest folder above it that does is one the
     * app can read. A folder the app cannot see into may still be there.
     */
    private boolean missing() {
        if (dir.exists()) {
            return false;
        }
        for (File up = dir.getParentFile(); up != null; up = up.getParentFile()) {
            if (up.exists()) {
                return up.canRead();
            }
        }
        return false;
    }

    /**
     * Names of the files of {@code type} in the folder (by extension, hidden ones aside). IOException when the folder
     * is unreadable even as root.
     */
    List<String> files(Catalog.Type type) throws IOException {
        List<String> names = new ArrayList<>();
        File[] files = dir.listFiles();
        if (files == null && !missing()) {
            Root.Result r = Root.run("cd " + Root.quote(dir.getPath()) + " 2>/dev/null || exit 0; for f in *; do "
                    + "[ -f \"$f\" ] && echo \"$f\"; done; exit 0", ROOT_TIMEOUT_SEC);
            if (!r.ok()) {
                throw new IOException("папка недоступна: " + r.error());
            }
            for (String name : r.out.split("\n")) {
                if (!name.isEmpty() && !name.startsWith(".") && type.extension(name) != null) {
                    names.add(name);
                }
            }
            return names;
        }
        for (File f : files == null ? new File[0] : files) {
            if (f.isFile() && !f.getName().startsWith(".") && type.extension(f.getName()) != null) {
                names.add(f.getName());
            }
        }
        return names;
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
        if (missing()) {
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

    /**
     * Moves {@code src} into the folder as {@code name}; false, leaving {@code src} where it is, when the folder already
     * has a file of that name. Renames it when the app may, else moves it as root.
     */
    boolean take(File src, String name) throws IOException {
        File dst = new File(dir, name);
        if (dst.exists()) {
            return false;
        }
        if ((dir.isDirectory() || dir.mkdirs()) && src.renameTo(dst)) {
            return true;
        }
        String to = Root.quote(dst.getPath());
        Root.Result r = Root.run("[ -e " + to + " ] && exit 3; mkdir -p " + Root.quote(dir.getPath()) + " && mv "
                + Root.quote(src.getPath()) + " " + to, ROOT_TIMEOUT_SEC);
        if (r.exit == 3) {
            return false;
        }
        if (!r.ok()) {
            throw new IOException("не удалось перенести " + name + ": " + r.error());
        }
        return true;
    }
}
