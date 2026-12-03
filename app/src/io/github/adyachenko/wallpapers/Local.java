package io.github.adyachenko.wallpapers;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What of the catalog is already in the folders. A file {@code <id>.<ext>} of an item of the catalog counts; its
 * sha256 is computed once and remembered by size and mtime ({@link Known}), so showing the screen does not reread
 * the videos.
 */
final class Local {
    enum State {
        /** No file. */
        NONE,
        /** The file is the video of the catalog. */
        DOWNLOADED,
        /** A file with this name, but another video: an older version or something broken. */
        OUTDATED,
        /** The file changed since its sha256 was computed: compute it again. */
        UNKNOWN,
    }

    /** A file in the folder. */
    static final class Entry {
        final String id;
        final long size;
        /** Seconds. */
        final long mtime;

        Entry(String id, long size, long mtime) {
            this.id = id;
            this.size = size;
            this.mtime = mtime;
        }
    }

    /** The sha256 computed for a file of this size and mtime. */
    static final class Known {
        final long size;
        final long mtime;
        final String sha256;

        Known(long size, long mtime, String sha256) {
            this.size = size;
            this.mtime = mtime;
            this.sha256 = sha256;
        }
    }

    private Local() {
    }

    static State classify(Catalog.Item item, Entry file, Known known) {
        if (file == null) {
            return State.NONE;
        }
        if (file.size != item.size) {
            return State.OUTDATED;
        }
        if (known == null || known.size != file.size || known.mtime != file.mtime) {
            return State.UNKNOWN;
        }
        return known.sha256.equals(item.sha256) ? State.DOWNLOADED : State.OUTDATED;
    }

    /** File names of {@code items} in their folder, to their ids. */
    static Map<String, String> names(Iterable<Catalog.Item> items) {
        Map<String, String> m = new HashMap<>();
        for (Catalog.Item it : items) {
            m.put(it.fileName(), it.id);
        }
        return m;
    }

    /** The catalog id of the file {@code name}, or null when it is none of {@code names} ({@link #names}). */
    static String idOf(String name, Map<String, String> names) {
        return names.get(name);
    }

    /** Lines {@code <size> <mtime seconds> <name>} (toybox stat -c '%s %Y %n') of the files in {@code names}. */
    static Map<String, Entry> parseStat(String out, Map<String, String> names) {
        Map<String, Entry> m = new LinkedHashMap<>();
        for (String line : out.split("\n")) {
            String[] p = line.trim().split(" ", 3);
            if (p.length != 3) {
                continue;
            }
            String name = p[2];
            int slash = name.lastIndexOf('/');
            if (slash >= 0) {
                name = name.substring(slash + 1);
            }
            String id = idOf(name, names);
            if (id == null) {
                continue;
            }
            try {
                m.put(id, new Entry(id, Long.parseLong(p[0]), Long.parseLong(p[1])));
            } catch (NumberFormatException e) {
                // not a stat line: an error message of the shell
            }
        }
        return m;
    }

    /** The cache file: one line {@code <path>\t<size>\t<mtime>\t<sha256>} per file. */
    static Map<String, Known> parseKnown(String text) {
        Map<String, Known> m = new HashMap<>();
        for (String line : text.split("\n")) {
            String[] p = line.split("\t");
            if (p.length != 4 || !p[3].matches("[0-9a-f]{64}")) {
                continue;
            }
            try {
                m.put(p[0], new Known(Long.parseLong(p[1]), Long.parseLong(p[2]), p[3]));
            } catch (NumberFormatException e) {
                // a broken line: computed again when needed
            }
        }
        return m;
    }

    static String formatKnown(Map<String, Known> m) {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Known> e : m.entrySet()) {
            if (e.getKey().contains("\t") || e.getKey().contains("\n")) {
                continue;
            }
            Known k = e.getValue();
            b.append(e.getKey()).append('\t').append(k.size).append('\t').append(k.mtime).append('\t')
                    .append(k.sha256).append('\n');
        }
        return b.toString();
    }
}
