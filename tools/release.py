#!/usr/bin/env python3
"""Publishes the release APK of the Wallpapers app to LXC 131 (<site>/app/, the address: site()).

    tools/release.py --notes "что нового" [--dry-run]

Takes app/build/wallpapers.apk (app/build.sh, signed by the release key) and app/AndroidManifest.xml; versionCode
must be above the published one. Writes build/release/app/wallpapers-<versionName>.apk and latest.json
(docs/CATALOG.md), puts them into /var/www/wallpapers/app/ of the CT through `ssh proxmox pct exec` (the previous
app/ is replaced as a whole) and checks over https that latest.json and the APK are the new ones.
Nothing else on the server is touched: the site and the service come from server/install.sh.
"""
import argparse
import hashlib
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.request
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "build" / "release"
CT = 131
WWW = "/var/www/wallpapers"


def site():
    """The public address of the catalog, https://host: WALLPAPERS_SITE or ~/.config/car-wallpapers/site (not kept in
    the repository)."""
    s = os.environ.get("WALLPAPERS_SITE", "")
    f = pathlib.Path.home() / ".config/car-wallpapers/site"
    if not s and f.is_file():
        s = f.read_text().strip()
    if not s:
        sys.exit(f"no catalog address: set WALLPAPERS_SITE or write it to {f}")
    return s.rstrip("/")


def die(msg):
    sys.exit(f"release: {msg}")


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def fetch(url):
    req = urllib.request.Request(url, headers={"Cache-Control": "no-cache", "User-Agent": "wallpapers-release"})
    with urllib.request.urlopen(req, timeout=20) as r:
        return r.read()


def published_code():
    try:
        return json.loads(fetch(f"{site()}/app/latest.json")).get("versionCode", 0)
    except (OSError, ValueError):
        return 0


def build(notes):
    apk = ROOT / "app/build/wallpapers.apk"
    if not apk.is_file():
        die("app/build/wallpapers.apk is missing: run app/build.sh")
    a = "{http://schemas.android.com/apk/res/android}"
    man = ET.parse(ROOT / "app/AndroidManifest.xml").getroot()
    code, name = int(man.get(a + "versionCode")), man.get(a + "versionName")
    published = published_code()
    if code <= published:
        die(f"versionCode {code} is not above the published {published}")
    if OUT.exists():
        shutil.rmtree(OUT)
    (OUT / "app").mkdir(parents=True)
    dst = OUT / "app" / f"wallpapers-{name}.apk"
    shutil.copy2(apk, dst)
    latest = {"format": 1, "versionCode": code, "versionName": name, "url": dst.name,
              "size": dst.stat().st_size, "sha256": sha256(dst), "notes": notes}
    (OUT / "app/latest.json").write_text(json.dumps(latest, ensure_ascii=False, indent=1) + "\n")
    print(f"  {name} (versionCode {code}), published was {published}")
    return latest


def upload():
    tar_path = OUT / "app.tar"
    with tarfile.open(tar_path, "w") as t:
        t.add(OUT / "app", arcname="app")
    script = (f"set -e; mkdir -p {WWW}; s=$(mktemp -d -p {WWW} .stage-XXXXXX); tar -x -C \"$s\" --no-same-owner; "
              f"chmod -R a+rX \"$s\"; rm -rf {WWW}/app.old; [ -d {WWW}/app ] && mv {WWW}/app {WWW}/app.old; "
              f"mv \"$s/app\" {WWW}/app; rm -rf {WWW}/app.old \"$s\"")
    with open(tar_path, "rb") as f:
        subprocess.run(["ssh", "proxmox", f"pct exec {CT} -- bash -c '{script}'"], stdin=f, check=True)
    tar_path.unlink()


def check(latest):
    deadline = time.time() + 30
    while json.loads(fetch(f"{site()}/app/latest.json")) != latest:
        if time.time() > deadline:
            die("https app/latest.json differs from the built one")
        time.sleep(2)
    if hashlib.sha256(fetch(f"{site()}/app/{latest['url']}")).hexdigest() != latest["sha256"]:
        die(f"https app/{latest['url']} differs from the built one")
    print(f"published {latest['versionName']}: {site()}/app/{latest['url']}")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--notes", required=True, help="what is new, shown by the app")
    p.add_argument("--dry-run", action="store_true", help="build build/release/ only")
    args = p.parse_args()
    if not args.notes.strip():
        die("--notes is empty")
    latest = build(args.notes)
    if args.dry_run:
        print(f"dry run: {OUT}")
        return
    upload()
    check(latest)


if __name__ == "__main__":
    main()
