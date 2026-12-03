#!/usr/bin/env python3
"""Builds the official wallpapers and publishes them to LXC 131 (https://wallpapers.example/).

    tools/publish.py [--dry-run] [--app --notes "что нового"]

Reads catalog/meta.toml, catalog/items/<id>.toml and media/<id>.mp4|.png|.jpg, checks them, makes posters
(ffmpeg) and writes dist/:
  official/files/<id>.<ext>, official/posters/<id>.jpg, official/official.json   (docs/CATALOG.md)
  site/index.html                                                                (from web/)
  app/wallpapers-<versionName>.apk, app/latest.json                              (with --app)
Upload through `ssh proxmox pct exec`: official/ goes to /var/www/wallpapers/official-<label>/, the
`official` symlink is switched atomically and older official-* are removed, index.html is replaced; users/,
catalog.json and (without --app) app/ stay. Then wallpapers-api rebuilds catalog.json (systemctl reload),
and the script checks over https that catalog.json lists the new official set and the files have the
right sizes.

  --app       also publish app/build/wallpapers.apk as app/wallpapers-<versionName>.apk + app/latest.json;
              versionCode must be above the published one; the published app/ is replaced
  --notes     "what is new" for app/latest.json (required with --app)
  --dry-run   build dist/ only
The service itself (code, unit, nginx) is deployed by server/deploy.sh.
"""
import argparse
import datetime
import hashlib
import json
import pathlib
import re
import shutil
import subprocess
import sys
import tarfile
import time
import tomllib
import urllib.request
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parent.parent
DIST = ROOT / "dist"
SITE = "https://wallpapers.example"
CT = 131
WWW = "/var/www/wallpapers"
ID_RE = re.compile(r"^[a-z0-9]+(-[a-z0-9]+)*$")
SIZE = (1920, 720)
POSTER = (960, 360)
FORMAT = 3
MEDIA = {".mp4": ("video", "h264"), ".png": ("image", "png"), ".jpg": ("image", "mjpeg")}
ITEM_KEYS = {"title", "description", "tags", "added"}


def die(msg):
    sys.exit(f"publish: {msg}")


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def probe(path):
    out = subprocess.run(["ffprobe", "-v", "error", "-select_streams", "V:0", "-show_entries",
                          "stream=width,height,codec_name:format=duration", "-of", "json", str(path)],
                         check=True, capture_output=True, text=True).stdout
    j = json.loads(out)
    s = j["streams"][0]
    dur = j.get("format", {}).get("duration")
    return s["codec_name"], int(s["width"]), int(s["height"]), round(float(dur), 2) if dur else None


def load_catalog():
    meta = tomllib.loads((ROOT / "catalog/meta.toml").read_text())
    extra = set(meta) - {"tagGroups", "tags"}
    if extra:
        die(f"meta.toml: unknown keys {sorted(extra)}")
    groups = meta.get("tagGroups", [])
    tags = meta.get("tags", [])
    grp_ids = {g["id"] for g in groups}
    tag_ids = {t["id"] for t in tags}
    for kind, lst in (("tag group", groups), ("tag", tags)):
        ids = [x["id"] for x in lst]
        if len(ids) != len(set(ids)):
            die(f"duplicate {kind} id")
        for x in lst:
            if not ID_RE.match(x["id"]) or not x.get("title"):
                die(f"{kind} {x!r}: bad id or no title")
    for t in tags:
        if t.get("group") not in grp_ids:
            die(f"tag {t['id']}: unknown group {t.get('group')!r}")

    items = []
    for f in sorted((ROOT / "catalog/items").glob("*.toml")):
        it = tomllib.loads(f.read_text())
        it["id"] = f.stem
        if not ID_RE.match(it["id"]) or it["id"].startswith("u-"):
            die(f"{f.name}: id must be lower-case latin, digits and '-', not starting with 'u-'")
        extra = set(it) - ITEM_KEYS - {"id"}
        if extra:
            die(f"{f.name}: unknown keys {sorted(extra)}")
        for key in ("title", "tags", "added"):
            if not it.get(key):
                die(f"{f.name}: {key} is missing")
        if not isinstance(it.get("description", ""), str):
            die(f"{f.name}: description must be a string")
        unknown = [t for t in it["tags"] if t not in tag_ids]
        if unknown:
            die(f"{f.name}: unknown tags {unknown} (add them to catalog/meta.toml)")
        added = it["added"]
        if not isinstance(added, datetime.date):
            added = datetime.date.fromisoformat(str(added))
        it["added"] = f"{added:%Y-%m-%d}T00:00:00Z"
        items.append(it)
    if not items:
        die("no items in catalog/items")
    ids = {it["id"] for it in items}
    for f in sorted((ROOT / "media").iterdir()):
        if not f.name.startswith(".") and f.stem not in ids:
            die(f"media/{f.name} has no catalog/items/{f.stem}.toml")
    items.sort(key=lambda it: it["id"])
    items.sort(key=lambda it: it["added"], reverse=True)
    return groups, tags, items


def media_file(item_id):
    found = [f for f in (ROOT / "media").glob(f"{item_id}.*") if f.suffix in MEDIA]
    others = [f for f in (ROOT / "media").glob(f"{item_id}.*") if f.suffix not in MEDIA]
    if others:
        die(f"media/{others[0].name}: only {', '.join(MEDIA)} are published")
    if len(found) != 1:
        die(f"media/{item_id}.*: need exactly one of {', '.join(MEDIA)}, found {len(found)}")
    return found[0]


def build(groups, tags, items):
    if DIST.exists():
        shutil.rmtree(DIST)
    off = DIST / "official"
    (off / "files").mkdir(parents=True)
    (off / "posters").mkdir()
    out = []
    for it in items:
        src = media_file(it["id"])
        kind, want = MEDIA[src.suffix]
        codec, w, h, dur = probe(src)
        if codec != want:
            die(f"{src.name}: codec {codec}, expected {want}")
        if (w, h) != SIZE:
            die(f"{src.name}: {w}x{h}, expected {SIZE[0]}x{SIZE[1]}")
        dst = off / "files" / src.name
        shutil.copy2(src, dst)
        poster = off / "posters" / f"{it['id']}.jpg"
        # first frame; halving a 1920x720 frame with "area" keeps pixel art crisp
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", str(src), "-frames:v", "1", "-map_metadata", "-1",
                        "-vf", f"scale={POSTER[0]}:{POSTER[1]}:flags=area,format=yuvj420p", "-q:v", "3",
                        str(poster)], check=True)
        entry = {"id": it["id"], "type": kind, "title": it["title"], "description": it.get("description", ""),
                 "tags": it["tags"], "file": f"official/files/{src.name}", "poster": f"official/posters/{poster.name}",
                 "width": w, "height": h}
        if kind == "video":
            if not dur:
                die(f"{src.name}: no duration")
            entry["duration"] = dur
        entry.update({"size": dst.stat().st_size, "sha256": sha256(dst), "added": it["added"]})
        out.append(entry)
        print(f"  {it['id']}: {kind} {w}x{h}{f' {dur}s' if kind == 'video' else ''} {entry['size'] // 1024} KiB")
    official = {"format": FORMAT, "tagGroups": groups, "tags": tags, "items": out}
    (off / "official.json").write_text(json.dumps(official, ensure_ascii=False, indent=1) + "\n")
    (DIST / "site").mkdir()
    for f in (ROOT / "web").iterdir():
        if f.is_file() and not f.name.startswith("."):
            shutil.copy2(f, DIST / "site" / f.name)
    return official


def fetch(url):
    req = urllib.request.Request(url, headers={"Cache-Control": "no-cache"})
    with urllib.request.urlopen(req, timeout=20) as r:
        return r.read()


def fetch_json(url):
    try:
        return json.loads(fetch(url))
    except Exception:
        return None


def build_app(notes):
    apk = ROOT / "app/build/wallpapers.apk"
    if not apk.is_file():
        die("app/build/wallpapers.apk is missing: run app/build.sh")
    a = "{http://schemas.android.com/apk/res/android}"
    man = ET.parse(ROOT / "app/AndroidManifest.xml").getroot()
    code, name = int(man.get(a + "versionCode")), man.get(a + "versionName")
    published = (fetch_json(f"{SITE}/app/latest.json") or {}).get("versionCode", 0)
    if code <= published:
        die(f"app versionCode {code} is not above the published {published}")
    (DIST / "app").mkdir()
    dst = DIST / "app" / f"wallpapers-{name}.apk"
    shutil.copy2(apk, dst)
    latest = {"format": 1, "versionCode": code, "versionName": name, "url": dst.name,
              "size": dst.stat().st_size, "sha256": sha256(dst), "notes": notes}
    (DIST / "app/latest.json").write_text(json.dumps(latest, ensure_ascii=False, indent=1) + "\n")
    print(f"  app {name} (versionCode {code}), published was {published}")


def upload(with_app):
    label = "official-" + datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    tar_path = ROOT / "build" / "dist.tar"
    tar_path.parent.mkdir(exist_ok=True)
    with tarfile.open(tar_path, "w") as t:
        t.add(DIST, arcname=".")
    app = (f'rm -rf {WWW}/app.old; [ -d {WWW}/app ] && mv {WWW}/app {WWW}/app.old; mv "$s/app" {WWW}/app; '
           f"rm -rf {WWW}/app.old; ") if with_app else ""
    script = (
        f"set -e; mkdir -p {WWW}; s=$(mktemp -d -p {WWW} .stage-XXXXXX); tar -x -C \"$s\" --no-same-owner; "
        f"chmod -R a+rX \"$s\"; "
        f"mv \"$s/official\" {WWW}/{label}; "
        f"for f in \"$s\"/site/*; do mv -f \"$f\" {WWW}/; done; "
        f"{app}"
        f"ln -sfn {label} {WWW}/.official.new; mv -T {WWW}/.official.new {WWW}/official; "
        f"for d in {WWW}/official-*; do [ \"$d\" = {WWW}/{label} ] || rm -rf \"$d\"; done; "
        f"rm -rf \"$s\"; systemctl reload wallpapers-api"
    )
    with open(tar_path, "rb") as f:
        subprocess.run(["ssh", "proxmox", f"pct exec {CT} -- bash -c '{script}'"], stdin=f, check=True)
    tar_path.unlink()
    print(f"  {WWW}/official -> {label}")


def check(official, with_app):
    want = {it["id"]: it for it in official["items"]}
    deadline = time.time() + 30
    while True:
        live = fetch_json(f"{SITE}/catalog.json") or {}
        got = {it["id"]: it for it in live.get("items", []) if it.get("source") == "official"}
        same = live.get("format") == FORMAT and got.keys() == want.keys() and all(
            {k: got[i].get(k) for k in it} == it for i, it in want.items())
        same = same and live.get("tags") == official["tags"] and live.get("tagGroups") == official["tagGroups"]
        if same:
            break
        if time.time() > deadline:
            die("https catalog.json does not list the published official set")
        time.sleep(2)
    for it in official["items"]:
        for path, size in ((it["file"], it["size"]), (it["poster"], None)):
            req = urllib.request.Request(f"{SITE}/{path}", method="HEAD")
            with urllib.request.urlopen(req, timeout=20) as r:
                if size is not None and int(r.headers["Content-Length"]) != size:
                    die(f"{path}: size differs on the server")
    if fetch(f"{SITE}/index.html") != (DIST / "site/index.html").read_bytes():
        die("https index.html differs from web/index.html")
    if with_app and fetch_json(f"{SITE}/app/latest.json") != json.loads((DIST / "app/latest.json").read_text()):
        die("https app/latest.json differs from the built one")
    users = sum(1 for it in live["items"] if it.get("source") == "user")
    print(f"published {len(want)} official items ({users} from users in the catalog): {SITE}/")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--dry-run", action="store_true")
    p.add_argument("--app", action="store_true")
    p.add_argument("--notes", default="")
    args = p.parse_args()
    if args.app and not args.notes.strip():
        die("--app needs --notes")
    for tool in ("ffmpeg", "ffprobe"):
        if not shutil.which(tool):
            die(f"{tool} is missing")

    print("== official")
    official = build(*load_catalog())
    if args.app:
        print("== app")
        build_app(args.notes)
    if args.dry_run:
        print(f"dry run: {DIST}")
        return
    print("== upload")
    upload(args.app)
    print("== check")
    check(official, args.app)


if __name__ == "__main__":
    main()
