package io.github.adyachenko.wallpapers;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * catalog.json, format 3 (docs/CATALOG.md): tag groups, tags and the items from the newest; every group with tags
 * is a block of chips. Unknown fields are skipped; an item that cannot be downloaded safely (bad id or type, no file
 * of its type, no size or sha256) is dropped, unknown tags of an item are dropped, a tag of an unknown group goes to
 * the group "Прочее".
 */
final class Catalog {
    static final int FORMAT = 3;
    /** The file on the head unit is {@code <id>.<ext>}: nothing that leaves the folder. */
    static final String ID = "[a-z0-9][a-z0-9-]{0,79}";
    static final String OTHER_GROUP = "";

    /** Live wallpapers and pictures: each kind has its own folder on the head unit. */
    enum Type {
        VIDEO("video", "video/mp4", ".mp4"),
        IMAGE("image", "image/jpeg", ".jpg", "image/png", ".png");

        final String json;
        /** Mime types and the extensions they go with, in pairs. */
        private final String[] files;

        Type(String json, String... files) {
            this.json = json;
            this.files = files;
        }

        static Type of(String json) {
            for (Type t : values()) {
                if (t.json.equals(json)) {
                    return t;
                }
            }
            return null;
        }

        /** The extension of {@code url} ({@code ".mp4"}), when it is one of this type; else null. */
        String extension(String url) {
            String path = url;
            int cut = path.indexOf('?');
            if (cut >= 0) {
                path = path.substring(0, cut);
            }
            int dot = path.lastIndexOf('.');
            if (dot < 0 || dot < path.lastIndexOf('/')) {
                return null;
            }
            String ext = path.substring(dot).toLowerCase(java.util.Locale.ROOT);
            for (int i = 1; i < files.length; i += 2) {
                if (files[i].equals(ext)) {
                    return ext;
                }
            }
            return null;
        }

        String mime(String ext) {
            for (int i = 1; i < files.length; i += 2) {
                if (files[i].equals(ext)) {
                    return files[i - 1];
                }
            }
            return files[0];
        }
    }

    /** The order of the grid. */
    enum Sort {
        /** By downloads, most first; ties in the order of the catalog. */
        POPULAR,
        /** The order of the catalog: newest first. */
        NEW,
    }

    static final class Tag {
        final String id;
        final String title;
        final String group;

        Tag(String id, String title, String group) {
            this.id = id;
            this.title = title;
            this.group = group;
        }
    }

    static final class TagGroup {
        final String id;
        final String title;
        final List<Tag> tags = new ArrayList<>();

        TagGroup(String id, String title) {
            this.id = id;
            this.title = title;
        }
    }

    static final class Item {
        final String id;
        final Type type;
        final String title;
        final String description;
        final List<String> tags;
        /** Absolute. */
        final String file;
        /** Of {@link #file}, with the dot: ".mp4", ".jpg", ".png". */
        final String extension;
        /** Absolute, or "" without a poster. */
        final String poster;
        final long size;
        final String sha256;
        final int width;
        final int height;
        /** Seconds; 0 for a picture. */
        final double duration;
        final String added;
        final long downloads;
        final String source;

        Item(String id, Type type, String title, String description, List<String> tags, String file,
                String extension, String poster, long size, String sha256, int width, int height, double duration,
                String added, long downloads, String source) {
            this.id = id;
            this.type = type;
            this.title = title;
            this.description = description;
            this.tags = tags;
            this.file = file;
            this.extension = extension;
            this.poster = poster;
            this.size = size;
            this.sha256 = sha256;
            this.width = width;
            this.height = height;
            this.duration = duration;
            this.added = added;
            this.downloads = downloads;
            this.source = source;
        }

        /** The name in the folder of its type. */
        String fileName() {
            return id + extension;
        }

        String mime() {
            return type.mime(extension);
        }
    }

    /** The catalog asks for a newer app. */
    static final class TooNew extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        final long format;

        TooNew(long format) {
            super("Каталог формата " + format + " — обновите приложение");
            this.format = format;
        }
    }

    final String url;
    final String updated;
    /** The groups shown as chips: every group with tags. */
    final List<TagGroup> groups;
    final Map<String, Tag> tags;
    final List<Item> items;
    final Map<String, Item> byId;
    /** Items dropped as broken: shown as a hint, not an error. */
    final int skipped;

    private Catalog(String url, String updated, List<TagGroup> groups, Map<String, Tag> tags, List<Item> items,
            int skipped) {
        this.url = url;
        this.updated = updated;
        this.groups = groups;
        this.tags = tags;
        this.items = items;
        this.skipped = skipped;
        Map<String, Item> m = new LinkedHashMap<>();
        for (Item it : items) {
            m.put(it.id, it);
        }
        this.byId = m;
    }

    /**
     * The catalog read from {@code text} downloaded from {@code url}. {@link TooNew} for a newer format,
     * IllegalArgumentException saying in Russian what is wrong otherwise.
     */
    static Catalog parse(String text, String url) {
        Map<String, Object> o = Json.object(text);
        long format = Json.integer(o, "format", 0);
        if (format > FORMAT) {
            throw new TooNew(format);
        }
        if (format != FORMAT) {
            throw new IllegalArgumentException(format == 0 ? "в каталоге нет format" : "каталог старого формата " + format);
        }

        Map<String, TagGroup> groups = new LinkedHashMap<>();
        for (Object v : Json.list(o, "tagGroups")) {
            Map<String, Object> g = Json.asMap(v);
            String id = Json.str(g, "id");
            if (!id.isEmpty() && !groups.containsKey(id)) {
                groups.put(id, new TagGroup(id, title(Json.str(g, "title"), id)));
            }
        }
        TagGroup other = new TagGroup(OTHER_GROUP, "Прочее");
        Map<String, Tag> tags = new LinkedHashMap<>();
        for (Object v : Json.list(o, "tags")) {
            Map<String, Object> t = Json.asMap(v);
            String id = Json.str(t, "id");
            if (id.isEmpty() || tags.containsKey(id)) {
                continue;
            }
            TagGroup g = groups.get(Json.str(t, "group"));
            if (g == null) {
                g = other;
            }
            Tag tag = new Tag(id, title(Json.str(t, "title"), id), g.id);
            tags.put(id, tag);
            g.tags.add(tag);
        }
        List<TagGroup> groupList = new ArrayList<>();
        for (TagGroup g : groups.values()) {
            if (!g.tags.isEmpty()) {
                groupList.add(g);
            }
        }
        if (!other.tags.isEmpty()) {
            groupList.add(other);
        }

        List<Item> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        int skipped = 0;
        for (Object v : Json.list(o, "items")) {
            Item it = item(Json.asMap(v), url, tags);
            if (it == null || !seen.add(it.id)) {
                skipped++;
                continue;
            }
            items.add(it);
        }
        return new Catalog(url, Json.str(o, "updated"), Collections.unmodifiableList(groupList), Collections.unmodifiableMap(tags),
                Collections.unmodifiableList(items), skipped);
    }

    private static Item item(Map<String, Object> o, String base, Map<String, Tag> known) {
        String id = Json.str(o, "id");
        String sha = Json.str(o, "sha256");
        long size = Json.integer(o, "size", 0);
        Type type = Type.of(Json.str(o, "type"));
        if (!id.matches(ID) || !sha.matches("[0-9a-f]{64}") || size <= 0 || type == null) {
            return null;
        }
        String file;
        String poster = "";
        try {
            file = Urls.resolve(base, Json.str(o, "file"));
        } catch (IllegalArgumentException e) {
            return null;
        }
        String ext = type.extension(Json.str(o, "file"));
        if (ext == null) {
            return null;
        }
        try {
            String p = Json.str(o, "poster");
            if (!p.isEmpty()) {
                poster = Urls.resolve(base, p);
            }
        } catch (IllegalArgumentException e) {
            poster = "";
        }
        List<String> tags = new ArrayList<>();
        for (Object t : Json.list(o, "tags")) {
            if (t instanceof String && known.containsKey(t) && !tags.contains(t)) {
                tags.add((String) t);
            }
        }
        return new Item(id, type, title(Json.str(o, "title"), id), Json.str(o, "description").trim(),
                Collections.unmodifiableList(tags), file, ext, poster, size, sha, (int) Json.integer(o, "width", 0),
                (int) Json.integer(o, "height", 0), type == Type.VIDEO ? Json.number(o, "duration", 0) : 0,
                Json.str(o, "added"), Math.max(0, Json.integer(o, "downloads", 0)), Json.str(o, "source"));
    }

    private static String title(String t, String id) {
        t = t.trim();
        return t.isEmpty() ? id : t;
    }

    /**
     * Items in the order of the catalog of {@code type} (null: any) carrying every tag of {@code tags} and, when
     * {@code only} is not null, with an id from it.
     */
    List<Item> filter(Type type, Collection<String> tags, Set<String> only) {
        List<Item> out = new ArrayList<>();
        for (Item it : items) {
            if (type != null && it.type != type) {
                continue;
            }
            if (only != null && !only.contains(it.id)) {
                continue;
            }
            if (!it.tags.containsAll(tags)) {
                continue;
            }
            out.add(it);
        }
        return out;
    }

    /** {@code items} (in the order of the catalog) in the order {@code sort}; a new list. */
    static List<Item> sort(List<Item> items, Sort sort) {
        List<Item> out = new ArrayList<>(items);
        if (sort == Sort.POPULAR) {
            // List.sort is stable: equal counts keep the order of the catalog.
            out.sort((a, b) -> Long.compare(b.downloads, a.downloads));
        }
        return out;
    }

    /** The tags that would still leave something on the screen: those of the items {@code filter} returns. */
    static Set<String> tagsOf(List<Item> items) {
        Set<String> out = new LinkedHashSet<>();
        for (Item it : items) {
            out.addAll(it.tags);
        }
        return out;
    }
}
