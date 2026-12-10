package io.github.adyachenko.wallpapers;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * Plain-JVM checks of the logic that does not need a device: catalog.json, the filters and orders, file checks,
 * latest.json, addresses and answers of the API. The argument is test/fixtures.
 */
public final class Checks {
    private static final String BASE = "https://wallpapers.example/catalog.json";
    private static final String SHA = "64e1ab2e4b1d3e1f4f0e3c6a7b0a1b2c3d4e5f60718293a4b5c6d7e8f9012345";
    private static int failed;
    private static int passed;

    public static void main(String[] args) throws IOException {
        File fixtures = new File(args.length > 0 ? args[0] : "test/fixtures");
        json();
        urls();
        catalog();
        filter();
        sort();
        fixture(fixtures);
        hashes();
        local();
        manifest();
        api();
        media();
        root();
        scoro();
        theme();
        blur();
        folder();
        if (failed > 0) {
            System.out.println(failed + " failed, " + passed + " passed");
            System.exit(1);
        }
        System.out.println("all " + passed + " passed");
    }

    private static void json() {
        Map<String, Object> o = Json.object("{\"a\": [1, 2.5, \"x\\u0041\\n\", true, null], \"b\": {\"c\": -3e2}}");
        check("json array", Json.list(o, "a").equals(Arrays.asList(1L, 2.5, "xA\n", true, null)));
        check("json nested number", Json.number(Json.asMap(o.get("b")), "c", 0) == -300.0);
        check("json integer from double", Json.integer(Json.asMap(o.get("b")), "c", 0) == -300);
        check("json missing key", Json.str(o, "zzz").isEmpty() && Json.integer(o, "zzz", 7) == 7);
        check("json BOM", Json.object("\uFEFF{\"x\":1}").get("x").equals(1L));
        for (String bad : new String[] {"", "{", "{\"a\":}", "[1,]", "{\"a\":1} x", "nul", "\"abc", "{a:1}",
            "[\"\\q\"]"}) {
            rejected("json " + bad, () -> Json.parse(bad));
        }
        rejected("json not an object", () -> Json.object("[1]"));
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            deep.append('[');
        }
        rejected("json too deep", () -> Json.parse(deep.toString()));
    }

    private static void urls() {
        check("relative path", Urls.resolve(BASE, "videos/a.mp4").equals("https://wallpapers.example/videos/a.mp4"));
        check("relative to a subdirectory", Urls.resolve("https://h/app/latest.json", "wallpapers-1.0.0.apk")
                .equals("https://h/app/wallpapers-1.0.0.apk"));
        check("parent path", Urls.resolve("https://h/app/latest.json", "../x.apk").equals("https://h/x.apk"));
        check("absolute stays", Urls.resolve(BASE, "https://cdn.example/v.mp4").equals("https://cdn.example/v.mp4"));
        check("latest.json next to the catalog",
                UpdateManifest.latestUrl(BASE).equals("https://wallpapers.example/app/latest.json"));
        check("latest.json next to a catalog in a folder",
                UpdateManifest.latestUrl("http://10.0.2.2:8765/test/catalog.json")
                        .equals("http://10.0.2.2:8765/test/app/latest.json"));
        rejected("not http", () -> Urls.resolve(BASE, "file:///etc/passwd"));
        rejected("empty", () -> Urls.resolve(BASE, ""));
        check("isHttp", Urls.isHttp("http://localhost:8765/catalog.json") && !Urls.isHttp("ftp://x/y")
                && !Urls.isHttp("catalog.json") && !Urls.isHttp("http:///x"));
        check("same origin", Urls.sameOrigin("https://h/a", "https://H:443/b"));
        check("other port", !Urls.sameOrigin("https://h/a", "https://h:8443/b"));
        check("other scheme", !Urls.sameOrigin("https://h/a", "http://h/b"));
        check("site of the catalog", Urls.site(BASE).equals("https://wallpapers.example/"));
        check("site of a catalog in a folder, query dropped",
                Urls.site("http://10.0.2.2:8765/test/catalog.json?v=2").equals("http://10.0.2.2:8765/test/"));
    }

    /** A video; {@code season} goes first among the tags: "winter", "city" or "" for none. */
    private static String item(String id, String season, String tags, String extra) {
        return entry(id, "video", "files/" + id + ".mp4", season, tags, extra);
    }

    private static String entry(String id, String type, String file, String season, String tags, String extra) {
        String all = season.isEmpty() ? tags : "\"" + season + "\"" + (tags.isEmpty() ? "" : "," + tags);
        return "{\"id\":\"" + id + "\",\"type\":\"" + type + "\",\"title\":\"T " + id + "\",\"tags\":[" + all
                + "],\"file\":\"" + file + "\",\"poster\":\"posters/" + id + ".jpg\",\"size\":100,"
                + "\"sha256\":\"" + SHA + "\"" + extra + "}";
    }

    private static String catalogText(String format, String items) {
        return "{\"format\":" + format + ",\"updated\":\"2026-12-03T12:00:00Z\",\"future\":{\"x\":[1,2]},"
                + "\"tagGroups\":[{\"id\":\"season\",\"title\":\"Сезон\"},"
                + "{\"id\":\"style\",\"title\":\"Стиль\"},{\"id\":\"time\",\"title\":\"Время\"},"
                + "{\"id\":\"empty\",\"title\":\"Пусто\"}],"
                + "\"tags\":[{\"id\":\"winter\",\"title\":\"Зима\",\"group\":\"season\"},"
                + "{\"id\":\"city\",\"title\":\"Город\",\"group\":\"season\"},"
                + "{\"id\":\"spring\",\"title\":\"Весна\",\"group\":\"season\"},"
                + "{\"id\":\"pixel\",\"title\":\"Пиксель\",\"group\":\"style\"},"
                + "{\"id\":\"night\",\"title\":\"Ночь\",\"group\":\"time\"},"
                + "{\"id\":\"day\",\"title\":\"День\",\"group\":\"time\"},"
                + "{\"id\":\"lost\",\"title\":\"Без группы\",\"group\":\"nope\"}],"
                + "\"items\":[" + items + "]}";
    }

    /**
     * Videos a, b, c, d and pictures p (jpg) and q (png), newest first, with downloads a 5, b 0, c 7, d 5, p 7, q
     * none; then broken and repeated items.
     */
    private static Catalog sample() {
        return Catalog.parse(catalogText("3", String.join(",",
                item("a", "winter", "\"pixel\",\"night\"", ",\"rating\":5,\"section\":\"old\",\"downloads\":5,"
                        + "\"duration\":20.5"),
                item("b", "winter", "\"night\"", ",\"downloads\":0"),
                item("c", "city", "\"pixel\",\"day\",\"unknown-tag\"", ",\"downloads\":7"),
                item("d", "city", "\"pixel\",\"night\",\"lost\",\"winter\"", ",\"downloads\":5"),
                entry("p", "image", "files/p.jpg", "winter", "\"day\"",
                        ",\"downloads\":7,\"width\":1920,\"height\":720,\"duration\":3"),
                entry("q", "image", "files/q.PNG", "city", "\"night\"", ",\"downloads\":-4"),
                item("Bad_ID", "city", "", ""),
                item("../evil", "city", "", ""),
                item("a", "city", "", ""),
                entry("notype", "", "files/notype.mp4", "", "", ""),
                entry("gif", "gif", "files/gif.gif", "", "", ""),
                entry("vjpg", "video", "files/vjpg.jpg", "", "", ""),
                entry("imp4", "image", "files/imp4.mp4", "", "", ""),
                entry("iwebp", "image", "files/iwebp.webp", "", "", ""),
                entry("noext", "image", "files/noext", "", "", ""),
                entry("dotdir", "video", "files.mp4/x", "", "", ""),
                entry("ftp", "video", "ftp://h/ftp.mp4", "", "", ""),
                "{\"id\":\"nosha\",\"type\":\"video\",\"file\":\"v.mp4\",\"size\":1}",
                "{\"id\":\"nosize\",\"type\":\"video\",\"file\":\"v.mp4\",\"sha256\":\"" + SHA + "\"}",
                "{\"id\":\"nofile\",\"type\":\"video\",\"size\":1,\"sha256\":\"" + SHA + "\"}",
                "{\"id\":\"oldvideo\",\"type\":\"video\",\"video\":\"v.mp4\",\"size\":1,\"sha256\":\"" + SHA + "\"}",
                "{\"id\":\"badsha\",\"type\":\"video\",\"file\":\"v.mp4\",\"size\":1,\"sha256\":\""
                        + SHA.toUpperCase() + "\"}",
                "17")), BASE);
    }

    private static void catalog() {
        Catalog c = sample();
        check("items kept in order", ids(c.items).equals(Arrays.asList("a", "b", "c", "d", "p", "q")));
        check("broken and duplicate items skipped", c.skipped == 17);
        check("unknown fields are ignored", c.items.get(0).title.equals("T a"));
        check("file resolved", c.items.get(0).file.equals("https://wallpapers.example/files/a.mp4"));
        check("poster resolved", c.items.get(0).poster.equals("https://wallpapers.example/posters/a.jpg"));
        Catalog.Item a = c.byId.get("a");
        Catalog.Item p = c.byId.get("p");
        Catalog.Item q = c.byId.get("q");
        check("video type, name and mime", a.type == Catalog.Type.VIDEO && a.fileName().equals("a.mp4")
                && a.mime().equals("video/mp4") && a.duration == 20.5);
        check("picture type, name and mime", p.type == Catalog.Type.IMAGE && p.fileName().equals("p.jpg")
                && p.mime().equals("image/jpeg") && p.file.equals("https://wallpapers.example/files/p.jpg"));
        check("png in capitals is .png", q.type == Catalog.Type.IMAGE && q.fileName().equals("q.png")
                && q.mime().equals("image/png"));
        check("a picture has no duration", p.duration == 0);
        check("picture size of the frame", p.width == 1920 && p.height == 720);
        check("downloads", a.downloads == 5 && c.byId.get("b").downloads == 0 && p.downloads == 7);
        check("negative downloads are none", q.downloads == 0);
        check("unknown tag of an item dropped", c.byId.get("c").tags.equals(Arrays.asList("city", "pixel", "day")));
        check("every group with tags is a chip group, empty group hidden, orphan tag in Прочее",
                c.groups.size() == 4 && c.groups.get(0).id.equals("season") && c.groups.get(1).id.equals("style")
                        && c.groups.get(3).id.equals(Catalog.OTHER_GROUP)
                        && c.groups.get(3).tags.get(0).id.equals("lost"));
        check("updated", c.updated.equals("2026-12-03T12:00:00Z"));
        try {
            Catalog.parse(catalogText("4", ""), BASE);
            check("format 4 is TooNew", false);
        } catch (Catalog.TooNew e) {
            check("format 4 is TooNew", e.format == 4 && e.getMessage().contains("обновите"));
        }
        rejected("format 2 is too old", () -> Catalog.parse(catalogText("2", item("a", "", "", "")), BASE));
        try {
            Catalog.parse(catalogText("2", ""), BASE);
        } catch (Catalog.TooNew e) {
            check("format 2 is not TooNew", false);
        } catch (IllegalArgumentException e) {
            check("format 2 says it is old", e.getMessage().contains("старого формата 2"));
        }
        rejected("no format", () -> Catalog.parse("{\"items\":[]}", BASE));
        rejected("broken JSON", () -> Catalog.parse("{\"format\":3,\"items\":[", BASE));
        rejected("array at the top", () -> Catalog.parse("[]", BASE));
        Catalog empty = Catalog.parse("{\"format\":3}", BASE);
        check("an empty catalog is fine", empty.items.isEmpty() && empty.groups.isEmpty());
    }

    private static void filter() {
        Catalog c = sample();
        Set<String> none = Collections.emptySet();
        Catalog.Type video = Catalog.Type.VIDEO;
        Catalog.Type image = Catalog.Type.IMAGE;
        check("all", ids(c.filter(null, none, null)).equals(Arrays.asList("a", "b", "c", "d", "p", "q")));
        check("season tag", ids(c.filter(null, set("winter"), null)).equals(Arrays.asList("a", "b", "d", "p")));
        check("item with two seasons", ids(c.filter(null, set("city"), null)).equals(Arrays.asList("c", "d", "q")));
        check("one tag", ids(c.filter(null, set("pixel"), null)).equals(Arrays.asList("a", "c", "d")));
        check("tags intersect", ids(c.filter(null, set("pixel", "night"), null)).equals(Arrays.asList("a", "d")));
        check("season and tags", ids(c.filter(null, set("city", "pixel", "night"), null)).equals(Arrays.asList("d")));
        check("disjoint tags", c.filter(null, set("day", "night"), null).isEmpty());
        check("only downloaded", ids(c.filter(null, none, set("b", "c", "q", "zzz")))
                .equals(Arrays.asList("b", "c", "q")));
        check("downloaded and tag", ids(c.filter(null, set("night"), set("b", "c", "q")))
                .equals(Arrays.asList("b", "q")));
        check("reachable tags", Catalog.tagsOf(c.filter(null, set("day"), null))
                .equals(set("city", "pixel", "day", "winter")));
        check("only videos", ids(c.filter(video, none, null)).equals(Arrays.asList("a", "b", "c", "d")));
        check("only pictures", ids(c.filter(image, none, null)).equals(Arrays.asList("p", "q")));
        check("type and tag intersect", ids(c.filter(image, set("winter"), null)).equals(Arrays.asList("p"))
                && ids(c.filter(video, set("day"), null)).equals(Arrays.asList("c")));
        check("type, tag and downloaded", ids(c.filter(image, set("night"), set("b", "q")))
                .equals(Arrays.asList("q")));
        check("reachable tags follow the type", Catalog.tagsOf(c.filter(image, none, null))
                .equals(set("winter", "day", "city", "night")));
        check("type with no match", c.filter(image, set("pixel"), null).isEmpty());
    }

    private static void sort() {
        Catalog c = sample();
        List<Catalog.Item> all = c.filter(null, Collections.<String>emptySet(), null);
        check("new is the order of the catalog", ids(Catalog.sort(all, Catalog.Sort.NEW))
                .equals(Arrays.asList("a", "b", "c", "d", "p", "q")));
        check("popular by downloads, ties in the order of the catalog",
                ids(Catalog.sort(all, Catalog.Sort.POPULAR)).equals(Arrays.asList("c", "p", "a", "d", "b", "q")));
        check("sorting leaves the list alone", ids(all).equals(Arrays.asList("a", "b", "c", "d", "p", "q")));
        check("popular after a filter", ids(Catalog.sort(c.filter(Catalog.Type.VIDEO, set("night"), null),
                Catalog.Sort.POPULAR)).equals(Arrays.asList("a", "d", "b")));
    }

    private static void fixture(File dir) throws IOException {
        File f = new File(dir, "catalog.json");
        String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        Catalog c = Catalog.parse(text, "http://10.0.2.2:8765/catalog.json");
        Set<String> none = Collections.emptySet();
        check("fixture parses", c.items.size() == 9 && c.skipped == 0 && c.groups.get(0).id.equals("season"));
        check("fixture has videos and pictures", c.filter(Catalog.Type.VIDEO, none, null).size() == 6
                && c.filter(Catalog.Type.IMAGE, none, null).size() == 3);
        // files/ is not in git: make.sh builds it, so a fresh checkout (CI) checks only what is committed.
        File files = new File(dir, "files");
        if (!files.isDirectory()) {
            System.out.println("no " + files + " (test/fixtures/make.sh): sizes and sha256 of the fixture not checked");
        }
        for (Catalog.Item it : c.items) {
            if (files.isDirectory()) {
                File v = new File(files, it.fileName());
                check("fixture " + it.id + " matches its size and sha256",
                        Hashes.check(v, it.size, it.sha256) == null);
            }
            check("fixture " + it.id + " has a poster", new File(dir, "posters/" + it.id + ".jpg").isFile());
        }
        String latest = new String(Files.readAllBytes(new File(dir, "app/latest.json").toPath()),
                StandardCharsets.UTF_8);
        UpdateManifest m = UpdateManifest.parse(latest, "http://10.0.2.2:8765/app/latest.json");
        check("fixture latest.json", m.url.equals("http://10.0.2.2:8765/app/wallpapers-1.0.0.apk"));
    }

    private static void hashes() throws IOException {
        String abc = Hashes.sha256(new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)));
        check("sha256 of abc", abc.equals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"));
        check("size and sha match", Hashes.mismatch(3, abc, 3, abc) == null);
        check("short file", "размер 2 байт вместо 3".equals(Hashes.mismatch(2, abc, 3, abc)));
        check("other content", "sha256 не совпадает".equals(Hashes.mismatch(3, SHA, 3, abc)));
        File tmp = File.createTempFile("wallpapers", ".mp4");
        try {
            Files.write(tmp.toPath(), "abc".getBytes(StandardCharsets.UTF_8));
            check("file check", Hashes.check(tmp, 3, abc) == null);
            check("file of another size", Hashes.check(tmp, 4, abc) != null);
            check("file with another sha", Hashes.check(tmp, 3, SHA) != null);
        } finally {
            tmp.delete();
        }
    }

    private static void local() {
        Catalog c = sample();
        Catalog.Item a = c.byId.get("a");
        Local.Entry file = new Local.Entry("a", 100, 1700000000);
        check("no file", Local.classify(a, null, null) == Local.State.NONE);
        check("other size", Local.classify(a, new Local.Entry("a", 99, 1), null) == Local.State.OUTDATED);
        check("never hashed", Local.classify(a, file, null) == Local.State.UNKNOWN);
        check("hashed, same", Local.classify(a, file, new Local.Known(100, 1700000000, SHA))
                == Local.State.DOWNLOADED);
        check("hashed, other content", Local.classify(a, file, new Local.Known(100, 1700000000,
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")) == Local.State.OUTDATED);
        check("touched since hashing", Local.classify(a, file, new Local.Known(100, 1700000001, SHA))
                == Local.State.UNKNOWN);
        Map<String, String> names = Local.names(c.items);
        check("id of a file", "a".equals(Local.idOf("a.mp4", names)) && "p".equals(Local.idOf("p.jpg", names))
                && "q".equals(Local.idOf("q.png", names)));
        check("foreign file", Local.idOf("zzz.mp4", names) == null && Local.idOf("a.mkv", names) == null
                && Local.idOf(".a.mp4.part", names) == null);
        check("a file of the other type", Local.idOf("a.jpg", names) == null && Local.idOf("p.mp4", names) == null
                && Local.idOf("p.png", names) == null);
        Map<String, Local.Entry> st = Local.parseStat(
                "100 1700000000 a.mp4\n5 1 /data/x/b.mp4\nstat: zzz: No such file\n7 2 other.mp4\n9 3 p.jpg\n", names);
        check("stat lines", st.size() == 3 && st.get("a").size == 100 && st.get("b").mtime == 1
                && st.get("p").size == 9);
        Map<String, Local.Known> known = new HashMap<>();
        known.put("/storage/emulated/0/Movies/Wallpapers/a.mp4", new Local.Known(100, 1700000000, SHA));
        Map<String, Local.Known> back = Local.parseKnown(Local.formatKnown(known) + "garbage\nx\t1\t2\tnotsha\n");
        Local.Known k = back.get("/storage/emulated/0/Movies/Wallpapers/a.mp4");
        check("hash cache round trip", back.size() == 1 && k.size == 100 && k.mtime == 1700000000
                && k.sha256.equals(SHA));
    }

    private static String latest(String code, String name, String url, String size, String sha) {
        return "{\"format\":1,\"versionCode\":" + code + ",\"versionName\":\"" + name + "\",\"url\":\"" + url
                + "\",\"size\":" + size + ",\"sha256\":\"" + sha + "\",\"notes\":\" новое \\n\",\"extra\":1}";
    }

    private static void manifest() {
        String at = "https://wallpapers.example/app/latest.json";
        UpdateManifest m = UpdateManifest.parse(latest("3", "1.2.0", "wallpapers-1.2.0.apk", "30000", SHA), at);
        check("a valid manifest is accepted", m.versionCode == 3 && m.notes.equals("новое"));
        check("url relative to latest.json", m.url.equals("https://wallpapers.example/app/wallpapers-1.2.0.apk"));
        check("the file name comes from versionName", m.fileName().equals("wallpapers-1.2.0.apk"));
        check("newer than 2", m.newerThan(2));
        check("not newer than 3", !m.newerThan(3) && !m.newerThan(4));
        rejected("format 2", () -> UpdateManifest.parse(latest("3", "1", "a.apk", "1", SHA).replace(
                "\"format\":1", "\"format\":2"), at));
        rejected("broken latest.json", () -> UpdateManifest.parse("{", at));
        rejected("no versionCode", () -> UpdateManifest.parse(latest("0", "1.2.0", "a.apk", "1", SHA), at));
        rejected("versionName leaving the directory",
                () -> UpdateManifest.parse(latest("3", "../x", "a.apk", "1", SHA), at));
        rejected("an APK from another server",
                () -> UpdateManifest.parse(latest("3", "1.2.0", "https://evil.example/a.apk", "1", SHA), at));
        rejected("an APK over http", () -> UpdateManifest.parse(
                latest("3", "1.2.0", "http://wallpapers.example/app/a.apk", "1", SHA), at));
        rejected("no url", () -> UpdateManifest.parse(latest("3", "1.2.0", "", "1", SHA), at));
        rejected("an empty APK", () -> UpdateManifest.parse(latest("3", "1.2.0", "a.apk", "0", SHA), at));
        rejected("a huge APK", () -> UpdateManifest.parse(
                latest("3", "1.2.0", "a.apk", String.valueOf(UpdateManifest.MAX_SIZE + 1), SHA), at));
        rejected("upper-case sha256",
                () -> UpdateManifest.parse(latest("3", "1.2.0", "a.apk", "1", SHA.toUpperCase()), at));
    }

    private static void api() {
        String client = "3b1c2d4e-0000-4000-8000-0123456789ab";
        check("api next to the catalog", Api.url(BASE, "downloads").equals("https://wallpapers.example/api/downloads"));
        check("api next to a catalog in a folder", Api.url("http://10.0.2.2:8765/test/catalog.json", "downloads")
                .equals("http://10.0.2.2:8765/test/api/downloads"));
        check("uploads of a client", Api.uploadsUrl(BASE, client)
                .equals("https://wallpapers.example/api/uploads?client=" + client));
        check("upload query", Api.uploadUrl(BASE, client, "Мой двор & сад", Arrays.asList("winter", "night"),
                "VID 1.mp4").equals("https://wallpapers.example/api/uploads?client=" + client
                + "&title=%D0%9C%D0%BE%D0%B9%20%D0%B4%D0%B2%D0%BE%D1%80%20%26%20%D1%81%D0%B0%D0%B4"
                + "&tags=winter%2Cnight&name=VID%201.mp4"));
        check("a long file name is cut", Api.uploadUrl(BASE, client, "t", Collections.<String>emptyList(),
                repeat("a", 130)).endsWith("&name=" + repeat("a", 120)));
        check("upload query without tags and name", Api.uploadUrl(BASE, client, "a+b", Collections.<String>emptyList(),
                "").equals("https://wallpapers.example/api/uploads?client=" + client + "&title=a%2Bb"));
        check("client id", Api.isClient(client) && !Api.isClient("") && !Api.isClient("x")
                && !Api.isClient(client.toUpperCase()));

        List<Api.Upload> ups = Api.parseUploads("{\"uploads\": ["
                + "{\"id\":\"up-1\",\"title\":\"Мой двор\",\"type\":\"image\",\"status\":\"pending\","
                + "\"created\":\"2026-12-04T09:00:00Z\"},"
                + "{\"id\":\"up-2\",\"title\":\"Ёлка\",\"type\":\"video\",\"status\":\"approved\","
                + "\"item\":\"w-7f3a9c2b\",\"created\":\"x\",\"extra\":[1]},"
                + "{\"id\":\"up-3\",\"status\":\"rejected\",\"reason\":\" Не по размеру \"},"
                + "{\"id\":\"up-4\",\"status\":\"rejected\",\"reason\":\"\"},"
                + "{\"id\":\"up-5\",\"status\":\"processing\"},{\"id\":\"up-6\",\"status\":\"failed\"},"
                + "{\"title\":\"без id\"}, 7, {\"id\":\"up-7\",\"status\":\"later\"}]}");
        check("uploads parsed, broken ones skipped", ups.size() == 7 && ups.get(0).id.equals("up-1")
                && ups.get(0).title.equals("Мой двор") && ups.get(0).type.equals("image")
                && ups.get(1).item.equals("w-7f3a9c2b"));
        check("upload statuses in Russian", ups.get(0).statusText().equals("на проверке")
                && ups.get(1).statusText().equals("в каталоге")
                && ups.get(2).statusText().equals("отклонено: Не по размеру")
                && ups.get(3).statusText().equals("отклонено")
                && ups.get(4).statusText().equals("перекодируется")
                && ups.get(5).statusText().equals("ошибка обработки")
                && ups.get(6).statusText().equals("later"));
        check("no uploads", Api.parseUploads("{\"uploads\":[]}").isEmpty() && Api.parseUploads("{}").isEmpty());
        rejected("uploads not JSON", () -> Api.parseUploads("<html>"));

        check("error message from the service", Api.errorMessage(409,
                "{\"error\":\"duplicate\",\"message\":\"Такой файл уже есть\"}").equals("Такой файл уже есть"));
        check("error without JSON", Api.errorMessage(502, "<html>Bad gateway</html>").equals("сервер ответил 502"));
        check("error 413 without a message", Api.errorMessage(413, "").equals("файл слишком большой"));

        check("title fits", Api.titleProblem(" Двор ") == null && Api.titleProblem(repeat("ё", 60)) == null);
        check("empty title", Api.titleProblem("   ") != null);
        check("long title", Api.titleProblem(repeat("ё", 61)) != null);
        check("title of emoji counted by characters", Api.titleProblem(repeat("\uD83C\uDF84", 60)) == null);

        long mb = 1024 * 1024;
        check("a video fits", Api.problems("video/mp4", 100 * mb, 300, 1920, 1080).isEmpty()
                && Api.problems("video/quicktime", 1, 0, 0, 0).isEmpty()
                && Api.problems("video/mp4", 1, 1, 1080, 1920).isEmpty()
                && Api.problems("video/mp4", 1, 1, 1920, 800).isEmpty());
        check("a picture fits", Api.problems("image/jpeg", 15 * mb, 0, 6000, 4000).isEmpty()
                && Api.problems("image/png", 1, 0, 10000, 2000).isEmpty()
                && Api.problems("image/webp", 1, 0, 0, 0).isEmpty());
        check("a big video", Api.problems("video/mp4", 100 * mb + 1, 10, 1920, 1080).size() == 1);
        check("a long video", Api.problems("video/mp4", mb, 300.5, 1920, 1080).size() == 1);
        check("a long big video", Api.problems("video/mp4", 101 * mb, 301, 1920, 1080).size() == 2);
        check("a video frame too wide", Api.problems("video/mp4", mb, 10, 1921, 1000).size() == 1
                && Api.problems("video/mp4", mb, 10, 1000, 1921).size() == 1);
        check("a video frame too tall", Api.problems("video/mp4", mb, 10, 1920, 1081).size() == 1
                && Api.problems("video/mp4", mb, 10, 1081, 1920).size() == 1
                && Api.problems("video/mp4", mb, 10, 2560, 1440).size() == 1);
        check("a big picture", Api.problems("image/png", 15 * mb + 1, 0, 1920, 720).size() == 1);
        check("a picture frame too large", Api.problems("image/jpeg", mb, 0, 6000, 4001).size() == 1
                && Api.problems("image/jpeg", mb, 0, 10001, 100).size() == 1);
        check("not taken formats", Api.problems("video/3gpp", 1, 1, 0, 0).size() == 1
                && Api.problems("image/gif", 1, 0, 0, 0).size() == 1 && Api.problems("", 1, 0, 0, 0).size() == 1);

        check("time of an upload", Api.when("2026-12-04T09:05:00Z", TimeZone.getTimeZone("Europe/Moscow"))
                .equals("4 декабря 12:05"));
        check("time that does not parse", Api.when("вчера", TimeZone.getTimeZone("UTC")).equals("вчера"));
    }

    private static void media() {
        Media v1 = new Media(1, true, "v1.mp4", "video/mp4", 1, 300, 10, 0, 0);
        Media v2 = new Media(2, true, "v2.mp4", "video/mp4", 1, 100, 10, 0, 0);
        Media p1 = new Media(1, false, "p1.jpg", "image/jpeg", 1, 200, 0, 0, 0);
        Media p2 = new Media(2, false, "p2.jpg", "image/jpeg", 1, 50, 0, 0, 0);
        List<Media> all = Media.newestFirst(Arrays.asList(v1, v2), Arrays.asList(p1, p2), 10);
        check("videos and pictures, newest first", all.equals(Arrays.asList(v1, p1, v2, p2)));
        check("at most the limit", Media.newestFirst(Arrays.asList(v1, v2), Arrays.asList(p1, p2), 3)
                .equals(Arrays.asList(v1, p1, v2)));
        check("only pictures", Media.newestFirst(Collections.<Media>emptyList(), Arrays.asList(p1, p2), 10)
                .equals(Arrays.asList(p1, p2)));
        check("a long video is not taken", !new Media(3, true, "x.mov", "video/quicktime", 1, 1, 301, 0, 0)
                .problems().isEmpty());
    }

    private static String repeat(String s, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) {
            b.append(s);
        }
        return b.toString();
    }

    private static void root() {
        check("shell quoting", Root.quote("/sdcard/it's here").equals("'/sdcard/it'\\''s here'"));
    }

    private static void scoro() {
        Catalog.Type v = Catalog.Type.VIDEO;
        Catalog.Type i = Catalog.Type.IMAGE;
        check("a video in a subfolder of scorowp/video",
                "video:Wallpapers/a.mp4".equals(Scoro.value("/storage/emulated/0/scorowp/video/Wallpapers", "a.mp4", v)));
        check("a video in scorowp/video itself", "video:a.mp4".equals(Scoro.value(Scoro.VIDEO_DIR, "a.mp4", v)));
        check("/sdcard and a trailing slash",
                "video:Мои/a.mp4".equals(Scoro.value("/sdcard/scorowp/video/Мои/", "a.mp4", v)));
        check("a picture in a subfolder of scorowp", "file:Wallpapers/a.jpg".equals(Scoro.value(
                "/storage/self/primary/scorowp/Wallpapers", "a.jpg", i)));
        check("a picture in scorowp itself", "file:a.png".equals(Scoro.value(Scoro.DIR, "a.png", i)));
        check("Scoro UI does not look two levels down",
                Scoro.value(Scoro.VIDEO_DIR + "/a/b", "a.mp4", v) == null && Scoro.value(Scoro.DIR + "/a/b", "a.jpg", i) == null);
        check("pictures in scorowp/video are not listed", Scoro.value(Scoro.VIDEO_DIR, "a.jpg", i) == null);
        check("videos outside scorowp/video are not listed", Scoro.value(Scoro.DIR + "/Wallpapers", "a.mp4", v) == null);
        check("other folders are not listed", !Scoro.lists("/storage/emulated/0/Movies/Wallpapers", v)
                && !Scoro.lists("/storage/emulated/0/scorowpx/video", v) && !Scoro.lists("/data/scorowp", i));
        check("the default folders are listed", Scoro.lists(Prefs.DEFAULT_VIDEO_FOLDER, v)
                && Scoro.lists(Prefs.DEFAULT_IMAGE_FOLDER, i));
        check("the old default folders are not", !Scoro.lists(Prefs.OLD_VIDEO_FOLDER, v)
                && !Scoro.lists(Prefs.OLD_IMAGE_FOLDER, i));
        check("the stamp is dropped", Scoro.name("video:ScoroLw2/009.mp4#1796361743173").equals("video:ScoroLw2/009.mp4")
                && Scoro.name("wallpaper").equals("wallpaper") && Scoro.name(null).isEmpty());
        check("the command sets the value with a stamp as one word", Scoro.setCommand("video:My's/a b.mp4", 42).equals(
                "content update --uri content://ru.scoro.x50.settings/key/launcher.wallpaper --bind "
                        + "'value:s:video:My'\\''s/a b.mp4#42'"));
        check("a video background is a file of scorowp/video",
                new java.io.File(Scoro.VIDEO_DIR, "ScoroLw2/009.mp4").equals(Scoro.file("video:ScoroLw2/009.mp4")));
        check("a picture background is a file of scorowp",
                new java.io.File(Scoro.DIR, "Wallpapers/a.jpg").equals(Scoro.file("file:Wallpapers/a.jpg")));
        check("the launcher's own pictures and odd values are no files", Scoro.file("wallpaper") == null
                && Scoro.file("custom") == null && Scoro.file("video:") == null && Scoro.file(null) == null
                && Scoro.file("file:../../data/x.jpg") == null);
        check("wallpaper and wpN are the launcher's own", Scoro.builtIn("wallpaper") && Scoro.builtIn("wp1")
                && Scoro.builtIn("wp30") && !Scoro.builtIn("custom") && !Scoro.builtIn("wpx")
                && !Scoro.builtIn("video:wp1.mp4") && !Scoro.builtIn(null));
    }

    /** Day and night decided as Scoro UI decides them. */
    private static void theme() {
        check("NIGHT and DAY are fixed", Scoro.dark("NIGHT", null, null, 12, "day", 1, false)
                && !Scoro.dark("DAY", null, null, 2, "night", 2, true) && Scoro.dark(" night ", null, null, 12, null, 0,
                        false));
        check("AUTO: day from 08:00 to 21:00 by default", !Scoro.dark("AUTO", null, null, 8, null, 0, true)
                && !Scoro.dark("AUTO", null, null, 20, null, 0, true) && Scoro.dark("AUTO", null, null, 21, null, 0,
                        false) && Scoro.dark("AUTO", null, null, 7, null, 0, false));
        check("AUTO: its own hours", !Scoro.dark("AUTO", "06:30", "18:00", 6, null, 0, true)
                && Scoro.dark("AUTO", "06:30", "18:00", 18, null, 0, false));
        check("AUTO: a day across midnight", !Scoro.dark("AUTO", "20:00", "06:00", 23, null, 0, true)
                && !Scoro.dark("AUTO", "20:00", "06:00", 3, null, 0, true)
                && Scoro.dark("AUTO", "20:00", "06:00", 12, null, 0, false));
        check("AUTO: an unreadable hour counts as 0, as in Scoro UI", Scoro.dark("AUTO", "x", "21:00", 22, null, 0, false)
                && !Scoro.dark("AUTO", "x", "21:00", 0, null, 0, true));
        check("CAR follows the car's light first", Scoro.dark("CAR", null, null, 12, "night", 1, false)
                && !Scoro.dark("CAR", null, null, 0, "day", 2, true));
        check("CAR without the car's light: the night mode of Android",
                Scoro.dark("CAR", null, null, 12, null, 2, false) && !Scoro.dark("CAR", null, null, 0, "", 1, true));
        check("CAR without either: the configuration", Scoro.dark("CAR", null, null, 12, null, 0, true)
                && !Scoro.dark("CAR", null, null, 12, null, 0, false));
        check("an unknown mode is CAR", Scoro.dark("SOMETHING", null, null, 12, "night", 0, false)
                && !Scoro.dark(null, null, null, 0, "day", 0, true));
    }

    /** The frosted background: the blur keeps flat colour flat, spreads an edge, and the scrim tints. */
    private static void blur() {
        int w = 20;
        int h = 6;
        int[] flat = new int[w * h];
        Arrays.fill(flat, 0xff336699);
        Blur.blur(flat, w, h, 4, 3);
        boolean same = true;
        for (int p : flat) {
            same &= p == 0xff336699;
        }
        check("a flat picture stays flat, edges included", same);
        int[] edge = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                edge[y * w + x] = x < w / 2 ? 0xff000000 : 0xffffffff;
            }
        }
        Blur.blur(edge, w, h, 2, 3);
        int left = edge[2 * w] & 0xff;
        int mid = edge[2 * w + w / 2 - 1] & 0xff;
        int mid2 = edge[2 * w + w / 2] & 0xff;
        int right = edge[2 * w + w - 1] & 0xff;
        check("an edge is smoothed into a ramp", left == 0 && right == 255 && mid > 0 && mid < mid2 && mid2 < 255);
        check("the blur keeps the picture opaque", edge[w + 7] >>> 24 == 255);
        int[] px = {0xff000000, 0xffffffff};
        Blur.over(px, 0x80ffffff);
        check("a half white scrim over black and white", px[0] == 0xff808080 && px[1] == 0xffffffff);
        int[] opaque = {0xff123456};
        Blur.over(opaque, 0xffabcdef);
        check("an opaque scrim covers", opaque[0] == 0xffabcdef);
        int[] none = {0xff123456};
        Blur.over(none, 0x00ffffff);
        check("a clear scrim leaves the picture", none[0] == 0xff123456);
        check("a black frame is blank", Blur.blank(new int[] {0xff000000, 0xff030303, 0x00000000}));
        check("a dark night picture is not", !Blur.blank(new int[] {0xff000000, 0xff0a0c14})
                && !Blur.blank(new int[] {0xff000000, 0xff000010}));
    }

    private static void folder() throws IOException {
        File tmp = java.nio.file.Files.createTempDirectory("folder").toFile();
        try {
            File old = new File(tmp, "Movies/Wallpapers");
            check("made the old folder", old.mkdirs() && new File(old, "sub").mkdir());
            for (String name : new String[] {"a.mp4", "B.MP4", ".c.mp4.part", "d.jpg", "e.png", "f.gif"}) {
                java.nio.file.Files.write(new File(old, name).toPath(), name.getBytes(StandardCharsets.UTF_8));
            }
            Folder from = new Folder(old.getPath());
            List<String> videos = new ArrayList<>(from.files(Catalog.Type.VIDEO));
            List<String> pictures = new ArrayList<>(from.files(Catalog.Type.IMAGE));
            Collections.sort(videos);
            Collections.sort(pictures);
            check("videos by extension, hidden ones aside", videos.equals(Arrays.asList("B.MP4", "a.mp4")));
            check("pictures by extension", pictures.equals(Arrays.asList("d.jpg", "e.png")));
            Folder to = new Folder(new File(tmp, "scorowp/video/Wallpapers").getPath());
            check("a folder that is not there yet lists empty", to.list(new HashMap<>()).isEmpty());
            check("a file moves into a folder made on the way", to.take(new File(old, "a.mp4"), "a.mp4")
                    && new File(to.dir, "a.mp4").isFile() && !new File(old, "a.mp4").exists());
            java.nio.file.Files.write(new File(old, "a.mp4").toPath(), "other".getBytes(StandardCharsets.UTF_8));
            check("a file of the same name stays where it is", !to.take(new File(old, "a.mp4"), "a.mp4")
                    && new File(old, "a.mp4").isFile() && new File(to.dir, "a.mp4").length() == "a.mp4".length());
        } finally {
            deleteTree(tmp);
        }
    }

    private static void deleteTree(File f) {
        File[] in = f.listFiles();
        if (in != null) {
            for (File x : in) {
                deleteTree(x);
            }
        }
        f.delete();
    }

    private static List<String> ids(List<Catalog.Item> items) {
        String[] out = new String[items.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = items.get(i).id;
        }
        return Arrays.asList(out);
    }

    private static Set<String> set(String... s) {
        return new HashSet<>(Arrays.asList(s));
    }

    private static void rejected(String what, Runnable r) {
        try {
            r.run();
            check(what + " is rejected", false);
        } catch (IllegalArgumentException e) {
            check(what + " is rejected", true);
        }
    }

    private static void check(String what, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL " + what);
        }
    }
}
