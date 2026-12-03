#!/usr/bin/env python3
"""wallpapers-api: uploads, download counts and catalog.json for https://wallpapers.example/.

Two HTTP listeners in one process, both behind nginx in LXC 131:
  public  127.0.0.1:8090  POST /api/downloads, POST /api/uploads, GET /api/uploads; anything else is 404
  admin   127.0.0.1:8091  /api/admin/... (nginx :8080 with Basic Auth); changing requests need an allowed Origin

State lives in --data (default /var/lib/wallpapers):
  db.sqlite              uploads, user items, downloads
  incoming/up-<id>.<ext> uploaded sources waiting for moderation (outside the web root)
  work/                  transcoding scratch
  public/catalog.json    catalog served as /catalog.json (rebuilt atomically)
  public/users/files/, public/users/posters/   approved user wallpapers served as /users/...

Official wallpapers come from --official (official.json written by tools/publish.py). SIGHUP rebuilds
catalog.json at once (systemctl reload wallpapers-api).

Python stdlib + sqlite3 + ffmpeg/ffprobe. Contract: docs/API.md, docs/CATALOG.md.
"""
import argparse
import dataclasses
import datetime
import hashlib
import http.server
import ipaddress
import json
import logging
import mmap
import os
import pathlib
import queue
import re
import secrets
import shutil
import signal
import sqlite3
import struct
import subprocess
import threading
import time
import traceback
import urllib.parse

log = logging.getLogger("wallpapers-api")

MiB = 1 << 20
GiB = 1 << 30
WIDTH, HEIGHT = 1920, 720
POSTER = (960, 360)

ID_RE = re.compile(r"^[a-z0-9]+(-[a-z0-9]+)*$")
CLIENT_RE = re.compile(r"^[0-9a-f-]{36}$")
UPLOAD_ID_RE = re.compile(r"^up-[0-9a-f]{16}$")
ITEM_ID_RE = re.compile(r"^u-[0-9a-f]{8}$")
LENGTH_RE = re.compile(r"[0-9]{1,15}")
CTRL_RE = re.compile(r"[\x00-\x1f\x7f\u200b-\u200f\u202a-\u202e\u2066-\u2069\ufeff]")

# Content-Type -> (kind, forced demuxer, extension of the stored source)
UPLOAD_TYPES = {
    "video/mp4": ("video", "mov", "mp4"),
    "video/quicktime": ("video", "mov", "mp4"),
    "image/jpeg": ("image", "jpeg_pipe", "jpg"),
    "image/png": ("image", "png_pipe", "png"),
    "image/webp": ("image", "webp_pipe", "webp"),
}
IMAGE_CODECS = {"jpeg_pipe": "mjpeg", "png_pipe": "png", "webp_pipe": "webp"}
VIDEO_CODECS = {"h264", "hevc", "mpeg4", "vp9", "av1"}
QUEUED = ("pending", "processing")


@dataclasses.dataclass
class Config:
    data: pathlib.Path = pathlib.Path("/var/lib/wallpapers")
    official: pathlib.Path = pathlib.Path("/var/www/wallpapers/official/official.json")
    public_addr: tuple = ("127.0.0.1", 8090)
    admin_addr: tuple = ("127.0.0.1", 8091)
    admin_origins: tuple = ()
    max_video: int = 50 * MiB
    max_image: int = 15 * MiB
    max_duration: float = 60.0
    # a video frame in either orientation: the longer side, the shorter side and the area of 1920x1080
    max_video_side: int = 1920
    max_video_short_side: int = 1080
    max_video_pixels: int = 1920 * 1080
    max_image_side: int = 10000
    max_image_pixels: int = 24_000_000
    per_client: int = 5
    per_ip: int = 5  # pending uploads from one address (IPv6: one /64)
    queue_items: int = 50
    queue_bytes: int = 3 * GiB
    min_free: int = 1 * GiB
    concurrent_uploads: int = 3
    rebuild_interval: float = 60.0
    ffmpeg: str = "ffmpeg"
    ffprobe: str = "ffprobe"
    ffmpeg_timeout: float = 1800.0
    probe_timeout: float = 60.0
    # address space caps of ffprobe/ffmpeg (prlimit --as): a decoder bomb fails with ENOMEM inside the child
    # instead of growing the service cgroup to its MemoryMax; 0 = no cap. Measured in LXC 131 (ffmpeg 7.1):
    # ffprobe of a 24 Mpx PNG peaks at 321 MB; a 1080p -> 1920x720 transcode (H.264, HEVC 10-bit 60 fps in
    # either orientation, VP9, AV1 10-bit) at 549-626 MB of address space (VmPeak) and 214-268 MB resident
    probe_memory: int = 512 * MiB
    ffmpeg_memory: int = 768 * MiB
    read_timeout: float = 120.0  # one socket read
    # a request body must arrive within body_grace + Content-Length / body_rate seconds
    body_grace: float = 30.0
    body_rate: int = 64 * 1024


class ApiError(Exception):
    def __init__(self, status, error, message):
        super().__init__(message)
        self.status, self.error, self.message = status, error, message


class MediaError(Exception):
    pass


def utcnow():
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def clean_text(value, maxlen, field, required):
    text = " ".join(CTRL_RE.sub(" ", value or "").split())
    if required and not text:
        raise ApiError(400, "bad_request", f"Пустое поле {field}")
    if len(text) > maxlen:
        raise ApiError(400, "bad_request", f"Поле {field} длиннее {maxlen} символов")
    return text


def clean_name(value):
    base = re.split(r"[/\\]", value or "")[-1]
    return " ".join(CTRL_RE.sub(" ", base).split())[:120]


def check_client(value):
    client = (value or "").lower()
    if not CLIENT_RE.match(client):
        raise ApiError(400, "bad_request", "Плохой client")
    return client


def parse_length(value):
    """Content-Length as int; None when it is not 1-15 ASCII digits."""
    return int(value) if value is not None and LENGTH_RE.fullmatch(value) else None


def ip_key(value):
    """The address the per-address limits count by: IPv4 as is, IPv6 as its /64; None if not an address."""
    try:
        addr = ipaddress.ip_address((value or "").strip())
    except ValueError:
        return None
    if addr.version == 6:
        if addr.ipv4_mapped:
            return str(addr.ipv4_mapped)
        return str(ipaddress.ip_network(f"{addr}/64", strict=False))
    return str(addr)


# ---------- image headers ----------
# Frame sizes straight from the file, before any decoder allocates a frame: a few hundred KB of PNG or WebP
# can declare a 20000x20000 picture. Every picture of a concatenated file counts (the *_pipe demuxers
# split them into frames).

PNG_SIG = b"\x89PNG\r\n\x1a\n"
JPEG_SOF = {*range(0xC0, 0xD0)} - {0xC4, 0xC8, 0xCC}  # DHT, JPG and DAC share the range


def _png_sizes(m):
    sizes, pos, n = [], 0, len(m)
    while m[pos:pos + 8] == PNG_SIG:
        pos += 8
        while True:
            if pos + 8 > n:
                return sizes
            length, kind = struct.unpack_from(">I4s", m, pos)
            if kind == b"IHDR" and pos + 16 <= n:
                sizes.append(struct.unpack_from(">II", m, pos + 8))
            pos += 12 + length
            if kind == b"IEND":
                break
    return sizes


def _jpeg_sizes(m):
    sizes, pos, n = [], 0, len(m)
    while m[pos:pos + 2] == b"\xff\xd8":
        pos += 2
        while pos < n:
            if m[pos] != 0xFF:
                return sizes  # broken structure: the decoder stops here too
            while pos < n and m[pos] == 0xFF:
                pos += 1
            if pos >= n:
                return sizes
            marker = m[pos]
            pos += 1
            if marker == 0xD9:  # EOI: another picture may follow right away
                break
            if 0xD0 <= marker <= 0xD7 or marker in (0x00, 0x01, 0xD8):
                continue
            if pos + 2 > n:
                return sizes
            length = struct.unpack_from(">H", m, pos)[0]
            if marker in JPEG_SOF and pos + 7 <= n:
                h, w = struct.unpack_from(">HH", m, pos + 3)
                sizes.append((w, h))
            pos += length
            if marker == 0xDA:  # entropy-coded data up to the next marker other than stuffing and RSTn
                while True:
                    pos = m.find(b"\xff", pos)
                    if pos < 0 or pos + 1 >= n:
                        return sizes
                    nxt = m[pos + 1]
                    if nxt == 0xFF:
                        pos += 1
                    elif nxt == 0x00 or 0xD0 <= nxt <= 0xD7:
                        pos += 2
                    else:
                        break
    return sizes


def _webp_chunks(m, pos, end, sizes, nested=False):
    while pos + 8 <= end:
        kind, length = m[pos:pos + 4], struct.unpack_from("<I", m, pos + 4)[0]
        data = pos + 8
        if kind == b"VP8X" and data + 10 <= end:
            w = int.from_bytes(m[data + 4:data + 7], "little") + 1
            h = int.from_bytes(m[data + 7:data + 10], "little") + 1
            sizes.append((w, h))
        elif kind == b"VP8 " and data + 10 <= end and m[data + 3:data + 6] == b"\x9d\x01\x2a":
            w, h = struct.unpack_from("<HH", m, data + 6)
            sizes.append((w & 0x3FFF, h & 0x3FFF))
        elif kind == b"VP8L" and data + 5 <= end and m[data] == 0x2F:
            bits = struct.unpack_from("<I", m, data + 1)[0]
            sizes.append(((bits & 0x3FFF) + 1, ((bits >> 14) & 0x3FFF) + 1))
        elif kind == b"ANMF" and data + 16 <= end and not nested:
            _webp_chunks(m, data + 16, min(end, data + length), sizes, nested=True)
        pos = data + length + (length & 1)


def _webp_sizes(m):
    sizes, pos, n = [], 0, len(m)
    while m[pos:pos + 4] == b"RIFF" and m[pos + 8:pos + 12] == b"WEBP":
        end = min(n, pos + 8 + struct.unpack_from("<I", m, pos + 4)[0])
        _webp_chunks(m, pos + 12, end, sizes)
        pos = end + (end & 1)
    return sizes


IMAGE_SIZES = {"png_pipe": _png_sizes, "jpeg_pipe": _jpeg_sizes, "webp_pipe": _webp_sizes}


def image_sizes(path, demuxer):
    """Frame sizes declared in an image file; MediaError if it has none."""
    with open(path, "rb") as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as m:
        try:
            sizes = IMAGE_SIZES[demuxer](m)
        except (struct.error, IndexError, ValueError) as e:
            raise MediaError(f"bad {demuxer} header") from e
    if not sizes:
        raise MediaError(f"no {demuxer} frame header")
    return sizes


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(MiB), b""):
            h.update(block)
    return h.hexdigest()


def write_atomic(path, data, mode=0o644):
    tmp = path.with_name(f".{path.name}.{secrets.token_hex(4)}.tmp")
    with open(tmp, "wb") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    os.chmod(tmp, mode)
    os.replace(tmp, path)


def unlink(path):
    try:
        path.unlink()
    except FileNotFoundError:
        pass


SCHEMA = """
CREATE TABLE IF NOT EXISTS uploads (
    id TEXT PRIMARY KEY,
    client TEXT NOT NULL,
    ip TEXT NOT NULL DEFAULT '',
    title TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    tags TEXT NOT NULL DEFAULT '[]',
    name TEXT NOT NULL DEFAULT '',
    type TEXT NOT NULL,
    demuxer TEXT NOT NULL,
    ext TEXT NOT NULL,
    size INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    width INTEGER NOT NULL,
    height INTEGER NOT NULL,
    duration REAL,
    status TEXT NOT NULL,
    reason TEXT NOT NULL DEFAULT '',
    error TEXT NOT NULL DEFAULT '',
    item TEXT,
    created TEXT NOT NULL,
    updated TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS uploads_client ON uploads (client, created);
CREATE INDEX IF NOT EXISTS uploads_status ON uploads (status);
CREATE INDEX IF NOT EXISTS uploads_sha256 ON uploads (sha256);
CREATE TABLE IF NOT EXISTS items (
    id TEXT PRIMARY KEY,
    upload TEXT NOT NULL,
    type TEXT NOT NULL,
    title TEXT NOT NULL,
    description TEXT NOT NULL,
    tags TEXT NOT NULL,
    ext TEXT NOT NULL,
    width INTEGER NOT NULL,
    height INTEGER NOT NULL,
    duration REAL,
    size INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    added TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS downloads (
    id TEXT NOT NULL,
    client TEXT NOT NULL,
    created TEXT NOT NULL,
    PRIMARY KEY (id, client)
) WITHOUT ROWID;
"""


class Store:
    """One sqlite connection shared by all threads, serialized by a lock."""

    def __init__(self, path):
        self.lock = threading.RLock()
        self.db = sqlite3.connect(str(path), check_same_thread=False, isolation_level=None)
        self.db.row_factory = sqlite3.Row
        with self.lock:
            self.db.execute("PRAGMA journal_mode=WAL")
            self.db.execute("PRAGMA synchronous=NORMAL")
            self.db.executescript(SCHEMA)
            if "ip" not in {r["name"] for r in self.db.execute("PRAGMA table_info(uploads)")}:
                self.db.execute("ALTER TABLE uploads ADD COLUMN ip TEXT NOT NULL DEFAULT ''")
            self.db.execute("CREATE INDEX IF NOT EXISTS uploads_ip ON uploads (ip, status)")

    def all(self, sql, args=()):
        with self.lock:
            return [dict(r) for r in self.db.execute(sql, args).fetchall()]

    def one(self, sql, args=()):
        rows = self.all(sql, args)
        return rows[0] if rows else None

    def run(self, sql, args=()):
        with self.lock:
            return self.db.execute(sql, args).rowcount

    def tx(self):
        return _Tx(self)


class _Tx:
    def __init__(self, store):
        self.store = store

    def __enter__(self):
        self.store.lock.acquire()
        try:
            self.store.db.execute("BEGIN IMMEDIATE")
        except BaseException:
            self.store.lock.release()
            raise
        return self.store.db

    def __exit__(self, exc_type, exc, tb):
        db = self.store.db
        try:
            if not exc_type:
                try:
                    db.execute("COMMIT")
                    return
                except BaseException:
                    self._rollback(db)
                    raise
            self._rollback(db)
        finally:
            self.store.lock.release()

    @staticmethod
    def _rollback(db):
        """Leaves no transaction open for the next user of the connection; the original error wins."""
        try:
            if db.in_transaction:
                db.execute("ROLLBACK")
        except sqlite3.Error:
            log.exception("ROLLBACK failed")


class Media:
    """ffprobe/ffmpeg with local files only: forced demuxer, file protocol, no playlists or URLs.

    Every child is first in line for the OOM killer (choom) and has its address space capped (prlimit), so a
    decoder bomb dies alone instead of taking the service down; -max_pixels stops decoders from allocating
    frames beyond the API limits."""

    def __init__(self, cfg):
        self.cfg = cfg
        self.prlimit = shutil.which("prlimit")  # util-linux; absent on macOS, where tests run without caps
        self.choom = shutil.which("choom")

    def pixel_cap(self, kind):
        limit = self.cfg.max_video_pixels if kind == "video" else self.cfg.max_image_pixels
        return limit + limit // 4  # decoders check aligned (padded) frame sizes

    def _run(self, what, cmd, memory, timeout):
        if self.prlimit and memory:
            cmd = [self.prlimit, f"--as={memory}", "--", *cmd]
        if self.choom:
            cmd = [self.choom, "-n", "1000", "--", *cmd]
        # glibc reserves 64 MB of address space per thread arena; two arenas keep the cap close to real use
        env = {**os.environ, "MALLOC_ARENA_MAX": "2"}
        try:
            return subprocess.run(cmd, capture_output=True, text=True, errors="replace", timeout=timeout, env=env)
        except subprocess.TimeoutExpired as e:
            raise MediaError(f"{what} timeout") from e

    def _input(self, path, demuxer, kind):
        return ["-max_pixels", str(self.pixel_cap(kind)), "-protocol_whitelist", "file",
                "-format_whitelist", demuxer, "-f", demuxer, "-i", f"file:{path}"]

    def probe(self, path, demuxer, max_pixels=None):
        cmd = [self.cfg.ffprobe, "-v", "error", *(["-max_pixels", str(max_pixels)] if max_pixels else []),
               "-threads", "1", "-protocol_whitelist", "file", "-format_whitelist", demuxer,
               "-f", demuxer, "-select_streams", "V:0",
               "-show_entries", "stream=codec_name,width,height:format=duration", "-of", "json", f"file:{path}"]
        r = self._run("ffprobe", cmd, self.cfg.probe_memory, self.cfg.probe_timeout)
        if r.returncode:
            raise MediaError(r.stderr.strip()[-300:] or f"ffprobe exit {r.returncode}")
        try:
            j = json.loads(r.stdout)
            s = j["streams"][0]
            info = {"codec": s.get("codec_name", ""), "width": int(s.get("width") or 0),
                    "height": int(s.get("height") or 0)}
            dur = j.get("format", {}).get("duration")
            info["duration"] = round(float(dur), 2) if dur not in (None, "N/A") else None
        except (ValueError, KeyError, IndexError, TypeError) as e:
            raise MediaError("no video stream") from e
        return info

    def _ffmpeg(self, args):
        cmd = ["nice", "-n", "15", self.cfg.ffmpeg, "-nostdin", "-hide_banner", "-v", "error", "-y",
               "-threads", "1", "-filter_threads", "1", *args]
        r = self._run("ffmpeg", cmd, self.cfg.ffmpeg_memory, self.cfg.ffmpeg_timeout)
        if r.returncode:
            raise MediaError(r.stderr.strip()[-500:] or f"ffmpeg exit {r.returncode}")

    @staticmethod
    def _fill(fmt):
        # the centre crop comes first: scaling a portrait frame to the full width before cropping would build a
        # 1920x3413 intermediate frame
        return (f"crop='min(iw,ih*{WIDTH}/{HEIGHT})':'min(ih,iw*{HEIGHT}/{WIDTH})',"
                f"scale={WIDTH}:{HEIGHT}:flags=bicubic,setsar=1,format={fmt}")

    def video(self, src, demuxer, dst):
        self._ffmpeg([*self._input(src, demuxer, "video"), "-map", "0:V:0", "-an", "-sn", "-dn",
                      "-map_metadata", "-1", "-map_chapters", "-1", "-vf", self._fill("yuv420p"),
                      "-fpsmax", "30", "-t", str(self.cfg.max_duration),
                      "-c:v", "libx264", "-preset", "fast", "-crf", "20", "-profile:v", "high",
                      # a short lookahead keeps x264 near 100 MB at 1920x720 (30 frames take ~200 MB)
                      "-rc-lookahead", "10", "-threads", "1", "-movflags", "+faststart", "-fflags", "+bitexact",
                      "-f", "mp4", f"file:{dst}"])

    def image(self, src, demuxer, dst):
        png = dst.suffix == ".png"
        codec = ["-c:v", "png"] if png else ["-c:v", "mjpeg", "-q:v", "2"]
        self._ffmpeg([*self._input(src, demuxer, "image"), "-map", "0:V:0", "-frames:v", "1",
                      "-map_metadata", "-1", "-vf", self._fill("rgb24" if png else "yuvj420p"), *codec,
                      "-fflags", "+bitexact", "-flags:v", "+bitexact", "-f", "image2", "-update", "1",
                      f"file:{dst}"])

    def poster(self, src, demuxer, dst, at=0.0):
        seek = ["-ss", f"{at:.2f}"] if at else []
        self._ffmpeg([*seek, *self._input(src, demuxer, "image"), "-map", "0:V:0", "-frames:v", "1",
                      "-map_metadata", "-1", "-vf", f"scale={POSTER[0]}:{POSTER[1]}:flags=area,format=yuvj420p",
                      "-c:v", "mjpeg", "-q:v", "3", "-fflags", "+bitexact", "-flags:v", "+bitexact",
                      "-f", "image2", "-update", "1", f"file:{dst}"])


class App:
    def __init__(self, cfg):
        self.cfg = cfg
        self.data = pathlib.Path(cfg.data)
        self.incoming = self.data / "incoming"
        self.work = self.data / "work"
        self.public = self.data / "public"
        self.files = self.public / "users" / "files"
        self.posters = self.public / "users" / "posters"
        for d, mode in ((self.data, 0o711), (self.incoming, 0o711), (self.work, 0o700), (self.public, 0o755),
                        (self.public / "users", 0o755), (self.files, 0o755), (self.posters, 0o755)):
            d.mkdir(parents=True, exist_ok=True)
            os.chmod(d, mode)
        for f in self.work.iterdir():
            if f.is_dir():
                shutil.rmtree(f, ignore_errors=True)
            else:
                unlink(f)
        for f in self.incoming.glob("*.part"):
            unlink(f)
        self.store = Store(self.data / "db.sqlite")
        self.media = Media(cfg)
        self.lock = threading.Lock()  # upload reservations
        self.inflight = {}  # ("client", client) / ("ip", address) -> uploads being received
        self.inflight_count = 0
        self.inflight_bytes = 0
        self.slots = threading.BoundedSemaphore(cfg.concurrent_uploads)
        self.build_lock = threading.Lock()
        self.official = {"tagGroups": [], "tags": [], "items": []}
        self.jobs = queue.Queue()
        self.rebuild_cv = threading.Condition()
        self.rebuild_due = None  # "now" | "later" | None
        self.last_build = 0.0
        self.stopping = threading.Event()

    # ---------- catalog ----------

    def load_official(self):
        try:
            j = json.loads(pathlib.Path(self.cfg.official).read_text(encoding="utf-8"))
            if j.get("format") != 3:
                raise ValueError(f"official.json format {j.get('format')!r}")
            self.official = {"tagGroups": j.get("tagGroups", []), "tags": j.get("tags", []),
                             "items": j.get("items", [])}
        except FileNotFoundError:
            log.warning("no %s: catalog has user wallpapers only", self.cfg.official)
        except (ValueError, OSError) as e:
            log.error("bad %s: %s; keeping the previous official set", self.cfg.official, e)

    def tag_ids(self):
        return {t["id"] for t in self.official["tags"]}

    def official_ids(self):
        return {it["id"] for it in self.official["items"]}

    def build_catalog(self):
        with self.build_lock:
            self.load_official()
            tags = self.tag_ids()
            counts = {r["id"]: r["n"] for r in self.store.all("SELECT id, COUNT(*) AS n FROM downloads GROUP BY id")}
            items = []
            for it in self.official["items"]:
                items.append({**it, "downloads": counts.get(it["id"], 0), "source": "official"})
            for row in self.store.all("SELECT * FROM items"):
                item = self.user_item(row, tags)
                item["downloads"] = counts.get(row["id"], 0)
                item["source"] = "user"
                items.append(item)
            items.sort(key=lambda it: it["id"])
            items.sort(key=lambda it: it["added"], reverse=True)
            catalog = {"format": 3, "updated": utcnow(), "tagGroups": self.official["tagGroups"],
                       "tags": self.official["tags"], "items": items}
            write_atomic(self.public / "catalog.json",
                         json.dumps(catalog, ensure_ascii=False, separators=(",", ":")).encode())
            self.last_build = time.monotonic()
            return catalog

    @staticmethod
    def user_item(row, known_tags=None):
        tags = json.loads(row["tags"])
        if known_tags is not None:
            tags = [t for t in tags if t in known_tags]
        item = {"id": row["id"], "type": row["type"], "title": row["title"], "description": row["description"],
                "tags": tags, "file": f"users/files/{row['id']}.{row['ext']}",
                "poster": f"users/posters/{row['id']}.jpg", "width": row["width"], "height": row["height"]}
        if row["type"] == "video":
            item["duration"] = row["duration"]
        item.update({"size": row["size"], "sha256": row["sha256"], "added": row["added"]})
        return item

    def request_rebuild(self, now=False):
        with self.rebuild_cv:
            if now or self.rebuild_due is None:
                self.rebuild_due = "now" if now else "later"
            self.rebuild_cv.notify()

    def rebuild_loop(self):
        while not self.stopping.is_set():
            with self.rebuild_cv:
                while True:
                    if self.stopping.is_set():
                        return
                    if self.rebuild_due == "now":
                        break
                    if self.rebuild_due == "later":
                        wait = self.last_build + self.cfg.rebuild_interval - time.monotonic()
                        if wait <= 0:
                            break
                        self.rebuild_cv.wait(wait)
                    else:
                        self.rebuild_cv.wait()
                self.rebuild_due = None
            try:
                self.build_catalog()
            except Exception:
                log.exception("catalog rebuild failed")

    # ---------- public: downloads ----------

    def add_download(self, item_id, client):
        if not isinstance(item_id, str) or len(item_id) > 64 or not ID_RE.match(item_id):
            raise ApiError(400, "bad_request", "Плохой id")
        client = check_client(client if isinstance(client, str) else "")
        known = item_id in self.official_ids() or self.store.one("SELECT 1 FROM items WHERE id = ?", (item_id,))
        if not known:
            raise ApiError(404, "not_found", "Нет такой заставки в каталоге")
        if self.store.run("INSERT OR IGNORE INTO downloads (id, client, created) VALUES (?, ?, ?)",
                          (item_id, client, utcnow())):
            self.request_rebuild()

    # ---------- public: uploads ----------

    def reserve(self, client, ip, size):
        """Takes a queue slot for an upload that is about to be received; release() gives it back."""
        keys = (("client", client), ("ip", ip))
        with self.lock:
            rows = self.store.all("SELECT client, ip, size FROM uploads WHERE status IN (?, ?)", QUEUED)
            mine = sum(1 for r in rows if r["client"] == client) + self.inflight.get(keys[0], 0)
            if mine >= self.cfg.per_client:
                raise ApiError(429, "too_many", f"У вас уже {self.cfg.per_client} заставок на проверке")
            from_ip = sum(1 for r in rows if r["ip"] == ip) + self.inflight.get(keys[1], 0)
            if from_ip >= self.cfg.per_ip:
                raise ApiError(429, "too_many", f"С вашего адреса уже {self.cfg.per_ip} заставок на проверке")
            count = len(rows) + self.inflight_count
            used = sum(r["size"] for r in rows) + self.inflight_bytes
            if count >= self.cfg.queue_items or used + size > self.cfg.queue_bytes:
                raise ApiError(429, "queue_full", "Очередь на проверку заполнена, попробуйте позже")
            free = shutil.disk_usage(self.incoming).free - self.inflight_bytes
            if free - size < self.cfg.min_free:
                raise ApiError(507, "no_space", "На сервере мало места")
            for k in keys:
                self.inflight[k] = self.inflight.get(k, 0) + 1
            self.inflight_count += 1
            self.inflight_bytes += size

    def release(self, client, ip, size):
        with self.lock:
            for k in (("client", client), ("ip", ip)):
                self.inflight[k] -= 1
                if not self.inflight[k]:
                    del self.inflight[k]
            self.inflight_count -= 1
            self.inflight_bytes -= size

    def check_media(self, path, kind, demuxer):
        cap = None
        if kind == "image":
            try:
                sizes = image_sizes(path, demuxer)
            except MediaError as e:
                log.info("upload rejected by the header check: %s", e)
                raise ApiError(415, "unsupported_type", "Файл не похож на картинку заявленного типа") from e
            if any(max(w, h) > self.cfg.max_image_side or w * h > self.cfg.max_image_pixels for w, h in sizes):
                raise ApiError(413, "too_large", "Слишком большая картинка")
            cap = self.media.pixel_cap("image")
        try:
            info = self.media.probe(path, demuxer, cap)
        except MediaError as e:
            log.info("upload rejected by ffprobe: %s", e)
            raise ApiError(415, "unsupported_type", "Файл не похож на видео или картинку заявленного типа") from e
        w, h = info["width"], info["height"]
        if w < 16 or h < 16:
            raise ApiError(415, "unsupported_type", "Не удалось прочитать размер кадра")
        if kind == "video":
            if info["codec"] not in VIDEO_CODECS:
                raise ApiError(415, "unsupported_type", f"Видеокодек {info['codec']} не поддерживается")
            if info["duration"] is None or info["duration"] <= 0:
                raise ApiError(415, "unsupported_type", "Не удалось прочитать длительность")
            if info["duration"] > self.cfg.max_duration:
                raise ApiError(413, "too_large", f"Ролик длиннее {int(self.cfg.max_duration)} с")
            if (max(w, h) > self.cfg.max_video_side or min(w, h) > self.cfg.max_video_short_side
                    or w * h > self.cfg.max_video_pixels):
                side, short = self.cfg.max_video_side, self.cfg.max_video_short_side
                raise ApiError(413, "too_large", f"Кадр больше {side}×{short}")
        else:
            if info["codec"] != IMAGE_CODECS[demuxer]:
                raise ApiError(415, "unsupported_type", "Картинка не того типа, что указан в Content-Type")
            if max(w, h) > self.cfg.max_image_side or w * h > self.cfg.max_image_pixels:
                raise ApiError(413, "too_large", "Слишком большая картинка")
            info["duration"] = None
        return info

    def upload(self, query, headers, read, ip):
        client = check_client(query.get("client"))
        title = clean_text(query.get("title"), 60, "title", required=True)
        known = self.tag_ids()
        tags = []
        for t in (query.get("tags") or "").split(","):
            t = t.strip()
            if t in known and t not in tags:
                tags.append(t)
        name = clean_name(query.get("name"))
        if headers.get("Transfer-Encoding"):
            raise ApiError(411, "length_required", "Нужен Content-Length")
        if headers.get("Content-Length") is None:
            raise ApiError(411, "length_required", "Нужен Content-Length")
        size = parse_length(headers.get("Content-Length"))
        if size is None:
            raise ApiError(400, "bad_request", "Плохой Content-Length")
        ctype = (headers.get("Content-Type") or "").split(";")[0].strip().lower()
        if ctype not in UPLOAD_TYPES:
            raise ApiError(415, "unsupported_type", "Принимаются video/mp4, image/jpeg, image/png, image/webp")
        kind, demuxer, ext = UPLOAD_TYPES[ctype]
        limit = self.cfg.max_video if kind == "video" else self.cfg.max_image
        if size > limit:
            raise ApiError(413, "too_large", f"Файл больше {limit // MiB} МБ")
        if size == 0:
            raise ApiError(400, "bad_request", "Пустой файл")
        if not self.slots.acquire(blocking=False):
            raise ApiError(429, "busy", "Сервер занят другими загрузками, попробуйте позже")
        try:
            self.reserve(client, ip, size)
            try:
                return self._receive(client, ip, title, tags, name, kind, demuxer, ext, size, read)
            finally:
                self.release(client, ip, size)
        finally:
            self.slots.release()

    def _receive(self, client, ip, title, tags, name, kind, demuxer, ext, size, read):
        upload_id = f"up-{secrets.token_hex(8)}"
        part = self.incoming / f"{upload_id}.part"
        dst = self.incoming / f"{upload_id}.{ext}"
        h = hashlib.sha256()
        left = size
        try:
            with open(part, "xb") as f:
                while left:
                    block = read(min(MiB, left))
                    if not block:
                        raise ApiError(400, "incomplete", "Файл пришёл не целиком")
                    f.write(block)
                    h.update(block)
                    left -= len(block)
            digest = h.hexdigest()
            info = self.check_media(part, kind, demuxer)
            with self.lock, self.store.tx() as db:
                dup = db.execute("SELECT 1 FROM uploads WHERE sha256 = ? AND status IN ('pending', 'processing', "
                                 "'approved')", (digest,)).fetchone()
                dup = dup or db.execute("SELECT 1 FROM items WHERE sha256 = ?", (digest,)).fetchone()
                dup = dup or any(it.get("sha256") == digest for it in self.official["items"])
                if dup:
                    raise ApiError(409, "duplicate", "Такой файл уже есть в каталоге или на проверке")
                now = utcnow()
                os.chmod(part, 0o644)
                os.replace(part, dst)
                db.execute("INSERT INTO uploads (id, client, ip, title, tags, name, type, demuxer, ext, size, "
                           "sha256, width, height, duration, status, created, updated) "
                           "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?, ?)",
                           (upload_id, client, ip, title, json.dumps(tags), name, kind, demuxer, ext, size, digest,
                            info["width"], info["height"], info["duration"], now, now))
        except BaseException:
            unlink(part)
            unlink(dst)
            raise
        log.info("upload %s: %s %d bytes from %s at %s", upload_id, kind, size, client, ip)
        return {"id": upload_id, "status": "pending"}

    def client_uploads(self, client):
        client = check_client(client)
        rows = self.store.all("SELECT * FROM uploads WHERE client = ? ORDER BY created DESC, id LIMIT 200", (client,))
        return {"uploads": [self.public_upload(r) for r in rows]}

    @staticmethod
    def public_upload(row):
        out = {"id": row["id"], "title": row["title"], "type": row["type"], "status": row["status"],
               "created": row["created"]}
        if row["status"] == "approved":
            out["item"] = row["item"]
        if row["status"] == "rejected":
            out["reason"] = row["reason"]
        return out

    # ---------- admin ----------

    def admin_uploads(self, statuses):
        sql, args = "SELECT * FROM uploads", ()
        if statuses:
            sql += f" WHERE status IN ({','.join('?' * len(statuses))})"
            args = tuple(statuses)
        rows = self.store.all(sql + " ORDER BY created DESC, id LIMIT 500", args)
        out = []
        for r in rows:
            u = self.public_upload(r)
            u.update({"client": r["client"], "ip": r["ip"], "name": r["name"], "size": r["size"], "width": r["width"],
                      "height": r["height"], "duration": r["duration"], "tags": json.loads(r["tags"]),
                      "description": r["description"], "error": r["error"], "item": r["item"]})
            if r["status"] == "pending":
                u["file"] = f"incoming/{r['id']}.{r['ext']}"
            out.append(u)
        return {"uploads": out}

    def admin_items(self):
        counts = {r["id"]: r["n"] for r in self.store.all("SELECT id, COUNT(*) AS n FROM downloads GROUP BY id")}
        items = []
        for row in self.store.all("SELECT * FROM items ORDER BY added DESC, id"):
            item = self.user_item(row)
            item.update({"downloads": counts.get(row["id"], 0), "upload": row["upload"]})
            items.append(item)
        return {"tagGroups": self.official["tagGroups"], "tags": self.official["tags"], "items": items}

    def admin_fields(self, body, partial):
        known = self.tag_ids()
        out = {}
        if "title" in body or not partial:
            out["title"] = clean_text(body.get("title") if isinstance(body.get("title"), str) else "",
                                      60, "title", required=True)
        if "description" in body or not partial:
            d = body.get("description", "")
            out["description"] = clean_text(d if isinstance(d, str) else "", 300, "description", required=False)
        if "tags" in body or not partial:
            tags = body.get("tags", [])
            if not isinstance(tags, list) or not all(isinstance(t, str) for t in tags):
                raise ApiError(400, "bad_request", "tags — список id тегов")
            unknown = [t for t in tags if t not in known]
            if unknown:
                raise ApiError(400, "bad_request", f"Нет таких тегов: {', '.join(unknown)}")
            out["tags"] = list(dict.fromkeys(tags))
        return out

    def approve(self, upload_id, body):
        fields = self.admin_fields(body, partial=False)
        with self.store.tx() as db:
            row = db.execute("SELECT status FROM uploads WHERE id = ?", (upload_id,)).fetchone()
            if not row:
                raise ApiError(404, "not_found", "Нет такой загрузки")
            if row["status"] != "pending":
                raise ApiError(409, "conflict", f"Загрузка уже в статусе {row['status']}")
            db.execute("UPDATE uploads SET status = 'processing', title = ?, description = ?, tags = ?, updated = ? "
                       "WHERE id = ?", (fields["title"], fields["description"], json.dumps(fields["tags"]),
                                        utcnow(), upload_id))
        self.jobs.put(upload_id)
        log.info("upload %s approved, queued for processing", upload_id)
        return {"id": upload_id, "status": "processing"}

    @staticmethod
    def reject_reason(body):
        reason = body.get("reason", "")
        return clean_text(reason if isinstance(reason, str) else "", 200, "reason", required=False)

    def _reject_rows(self, db, rows, reason):
        """Marks pending/failed uploads rejected inside a transaction. A failed upload may still own an items row
        (the item was written, then publishing broke): it goes too. Returns what to clean up after the commit."""
        now, stale = utcnow(), []
        for r in rows:
            db.execute("UPDATE uploads SET status = 'rejected', reason = ?, updated = ? WHERE id = ?",
                       (reason, now, r["id"]))
            for it in db.execute("SELECT id, ext FROM items WHERE upload = ?", (r["id"],)).fetchall():
                db.execute("DELETE FROM items WHERE id = ?", (it["id"],))
                db.execute("DELETE FROM downloads WHERE id = ?", (it["id"],))
                stale.append((it["id"], it["ext"]))
        return stale

    def _drop_rejected(self, rows, stale):
        for r in rows:
            unlink(self.incoming / f"{r['id']}.{r['ext']}")
        for item_id, ext in stale:
            unlink(self.files / f"{item_id}.{ext}")
            unlink(self.posters / f"{item_id}.jpg")
        if stale:
            self.build_catalog()

    def reject(self, upload_id, body):
        reason = self.reject_reason(body)
        with self.store.tx() as db:
            row = db.execute("SELECT id, status, ext FROM uploads WHERE id = ?", (upload_id,)).fetchone()
            if not row:
                raise ApiError(404, "not_found", "Нет такой загрузки")
            if row["status"] not in ("pending", "failed"):
                raise ApiError(409, "conflict", f"Загрузка уже в статусе {row['status']}")
            stale = self._reject_rows(db, [row], reason)
        self._drop_rejected([row], stale)
        log.info("upload %s rejected", upload_id)
        return {"id": upload_id, "status": "rejected"}

    def reject_ip(self, body):
        ip = body.get("ip")
        if not isinstance(ip, str) or not ip or len(ip) > 64:
            raise ApiError(400, "bad_request", "Плохой ip")
        reason = self.reject_reason(body)
        with self.store.tx() as db:
            rows = db.execute("SELECT id, ext FROM uploads WHERE ip = ? AND status IN ('pending', 'failed')",
                              (ip,)).fetchall()
            stale = self._reject_rows(db, rows, reason)
        self._drop_rejected(rows, stale)
        log.info("%d uploads from %s rejected", len(rows), ip)
        return {"ip": ip, "rejected": len(rows)}

    def edit_item(self, item_id, body):
        fields = self.admin_fields(body, partial=True)
        if not fields:
            raise ApiError(400, "bad_request", "Нечего менять")
        with self.store.tx() as db:
            if not db.execute("SELECT 1 FROM items WHERE id = ?", (item_id,)).fetchone():
                raise ApiError(404, "not_found", "Нет такой заставки пользователя")
            if "tags" in fields:
                fields["tags"] = json.dumps(fields["tags"])
            sets = ", ".join(f"{k} = ?" for k in fields)
            db.execute(f"UPDATE items SET {sets} WHERE id = ?", (*fields.values(), item_id))
        self.build_catalog()
        return self.user_item(self.store.one("SELECT * FROM items WHERE id = ?", (item_id,)))

    def delete_item(self, item_id):
        with self.store.tx() as db:
            row = db.execute("SELECT ext, upload FROM items WHERE id = ?", (item_id,)).fetchone()
            if not row:
                raise ApiError(404, "not_found", "Нет такой заставки пользователя")
            db.execute("DELETE FROM items WHERE id = ?", (item_id,))
            db.execute("DELETE FROM downloads WHERE id = ?", (item_id,))
            db.execute("UPDATE uploads SET status = 'rejected', reason = 'Убрана из каталога', updated = ? "
                       "WHERE id = ?", (utcnow(), row["upload"]))
        self.build_catalog()
        unlink(self.files / f"{item_id}.{row['ext']}")
        unlink(self.posters / f"{item_id}.jpg")
        log.info("item %s deleted", item_id)

    # ---------- processing ----------

    def new_item_id(self):
        taken = self.official_ids()
        while True:
            item_id = f"u-{secrets.token_hex(4)}"
            if item_id not in taken and not self.store.one("SELECT 1 FROM items WHERE id = ?", (item_id,)):
                return item_id

    def process(self, upload_id):
        row = self.store.one("SELECT * FROM uploads WHERE id = ?", (upload_id,))
        if not row or row["status"] != "processing":
            return
        src = self.incoming / f"{upload_id}.{row['ext']}"
        item_id = self.new_item_id()
        out_ext = "mp4" if row["type"] == "video" else ("png" if row["ext"] == "png" else "jpg")
        tmp = self.work / item_id
        tmp.mkdir(mode=0o700)
        out, poster = tmp / f"{item_id}.{out_ext}", tmp / "poster.jpg"
        poster_dst = self.posters / f"{item_id}.jpg"
        try:
            if row["type"] == "video":
                self.media.video(src, row["demuxer"], out)
                info = self.media.probe(out, "mov")
                at = min(1.0, (info["duration"] or 0) / 2)
                self.media.poster(out, "mov", poster, at)
            else:
                self.media.image(src, row["demuxer"], out)
                info = self.media.probe(out, "png_pipe" if out_ext == "png" else "jpeg_pipe")
                info["duration"] = None
                self.media.poster(out, "png_pipe" if out_ext == "png" else "jpeg_pipe", poster)
            if (info["width"], info["height"]) != (WIDTH, HEIGHT):
                raise MediaError(f"result is {info['width']}x{info['height']}")
            size, digest = out.stat().st_size, sha256_file(out)
            for f in (out, poster):
                os.chmod(f, 0o644)
            os.replace(poster, poster_dst)
            os.replace(out, self.files / out.name)
            now = utcnow()
            with self.store.tx() as db:
                db.execute("INSERT INTO items (id, upload, type, title, description, tags, ext, width, height, "
                           "duration, size, sha256, added) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                           (item_id, upload_id, row["type"], row["title"], row["description"], row["tags"],
                            out_ext, info["width"], info["height"], info["duration"], size, digest, now))
                db.execute("UPDATE uploads SET status = 'approved', item = ?, error = '', updated = ? WHERE id = ?",
                           (item_id, now, upload_id))
            log.info("upload %s -> item %s (%d bytes)", upload_id, item_id, size)
        except Exception as e:
            log.error("upload %s failed: %s", upload_id, e)
            unlink(self.files / out.name)
            unlink(poster_dst)
            self.store.run("UPDATE uploads SET status = 'failed', error = ?, updated = ? WHERE id = ?",
                           (str(e)[-500:], utcnow(), upload_id))
            return
        finally:
            unlink(src)
            shutil.rmtree(tmp, ignore_errors=True)
        # the item is committed with its files: a failed rebuild is retried, it does not unpublish them
        try:
            self.build_catalog()
        except Exception:
            log.exception("catalog rebuild after %s failed, retrying later", item_id)
            self.request_rebuild()

    def worker_loop(self):
        while not self.stopping.is_set():
            try:
                upload_id = self.jobs.get(timeout=1)
            except queue.Empty:
                continue
            try:
                self.process(upload_id)
            except Exception:
                log.exception("processing %s crashed", upload_id)

    # ---------- lifecycle ----------

    def start(self):
        self.build_catalog()
        for r in self.store.all("SELECT id FROM uploads WHERE status = 'processing' ORDER BY updated"):
            self.jobs.put(r["id"])
        self.threads = [threading.Thread(target=self.worker_loop, name="worker", daemon=True),
                        threading.Thread(target=self.rebuild_loop, name="rebuild", daemon=True)]
        for t in self.threads:
            t.start()

    def stop(self):
        self.stopping.set()
        with self.rebuild_cv:
            self.rebuild_cv.notify_all()
        for t in getattr(self, "threads", []):
            t.join(timeout=5)


# ---------- HTTP ----------

PUBLIC_ROUTES = [
    ("POST", re.compile(r"^/api/downloads$"), "downloads"),
    ("POST", re.compile(r"^/api/uploads$"), "upload"),
    ("GET", re.compile(r"^/api/uploads$"), "uploads"),
]
ADMIN_ROUTES = [
    ("GET", re.compile(r"^/api/admin/uploads$"), "admin_uploads"),
    ("GET", re.compile(r"^/api/admin/items$"), "admin_items"),
    ("POST", re.compile(r"^/api/admin/uploads/(up-[0-9a-f]{16})/approve$"), "approve"),
    ("POST", re.compile(r"^/api/admin/uploads/(up-[0-9a-f]{16})/reject$"), "reject"),
    ("POST", re.compile(r"^/api/admin/uploads/reject-ip$"), "reject_ip"),
    ("PATCH", re.compile(r"^/api/admin/items/(u-[0-9a-f]{8})$"), "edit_item"),
    ("DELETE", re.compile(r"^/api/admin/items/(u-[0-9a-f]{8})$"), "delete_item"),
]
STATUSES = {"pending", "processing", "approved", "rejected", "failed"}


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "wallpapers-api"
    sys_version = ""

    def setup(self):
        self.timeout = self.server.app.cfg.read_timeout
        super().setup()

    @property
    def app(self):
        return self.server.app

    def log_message(self, fmt, *args):
        ip = self.headers.get("X-Real-IP") if getattr(self, "headers", None) else None
        log.info("%s %s %s", "admin" if self.server.admin else "public", ip or self.client_address[0], fmt % args)

    def do_GET(self):
        self.dispatch()

    do_POST = do_PATCH = do_DELETE = do_PUT = do_HEAD = do_OPTIONS = do_GET

    def dispatch(self):
        raw = self.headers.get("Content-Length")
        length = 0 if raw is None else parse_length(raw)
        self.body_left = length or 0
        self.body_broken = bool(self.headers.get("Transfer-Encoding")) or length is None
        # the whole body, not each read, has a deadline: a client trickling bytes cannot hold an upload slot
        cfg = self.app.cfg
        self.body_deadline = time.monotonic() + cfg.body_grace + self.body_left / cfg.body_rate
        # the request line arrives as latin-1; clients may send raw UTF-8 in the query
        url = urllib.parse.urlsplit(self.path.encode("latin-1").decode("utf-8", "replace"))
        try:
            try:
                q = urllib.parse.parse_qs(url.query, keep_blank_values=True, max_num_fields=20, errors="replace")
            except ValueError as e:
                raise ApiError(400, "bad_request", "Слишком много параметров") from e
            self.query = {k: v[0] for k, v in q.items()}
            routes = ADMIN_ROUTES if self.server.admin else PUBLIC_ROUTES
            for method, rx, name in routes:
                m = rx.match(url.path)
                if m and method == self.command:
                    if self.server.admin and method != "GET":
                        self.check_origin()
                    getattr(self, "h_" + name)(*m.groups())
                    return
            raise ApiError(404, "not_found", "Нет такого адреса")
        except ApiError as e:
            self.send_json(e.status, {"error": e.error, "message": e.message})
        except Exception:
            log.error("%s %s crashed:\n%s", self.command, url.path, traceback.format_exc())
            self.send_json(500, {"error": "internal", "message": "Внутренняя ошибка сервера"})
        finally:
            try:
                self.connection.settimeout(self.timeout)
            except OSError:
                pass

    def client_ip(self):
        """The client address from nginx (X-Real-IP), as the per-address limits count it."""
        return ip_key(self.headers.get("X-Real-IP")) or ip_key(self.client_address[0]) or self.client_address[0]

    def read_body(self, n):
        """Reads up to n bytes of the request body (one socket read); b"" at its end, when the client is gone
        or when the body deadline has passed."""
        n = min(n, self.body_left)
        if n <= 0:
            return b""
        data = b""
        left = self.body_deadline - time.monotonic()
        if left > 0:
            try:
                self.connection.settimeout(min(left, self.timeout))
                data = self.rfile.read1(n)
            except OSError:
                pass
        if not data:
            if time.monotonic() >= self.body_deadline:
                log.info("request body deadline passed with %d bytes unread", self.body_left)
            self.body_broken = True
            self.body_left = 0
            return b""
        self.body_left -= len(data)
        return data

    def drain(self):
        """Reads the rest of a refused upload: nginx streams it (proxy_request_buffering off) and answers 502
        if the upstream closes before taking the whole body. The body deadline applies here too."""
        if self.body_broken or self.body_left > self.app.cfg.max_video + MiB:
            return False
        while self.body_left > 0:
            if not self.read_body(MiB):
                return False
        return True

    def send_json(self, status, obj=None):
        body = b"" if obj is None else json.dumps(obj, ensure_ascii=False).encode()
        unread = self.body_broken or (self.body_left > 0 and not self.drain())
        self.send_response(status)
        if status != 204:
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        if unread:
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        if body and self.command != "HEAD":
            self.wfile.write(body)

    def read_json(self, limit=16 * 1024):
        if self.headers.get("Content-Length") is None:
            raise ApiError(411, "length_required", "Нужен Content-Length")
        length = parse_length(self.headers.get("Content-Length"))
        if length is None:
            raise ApiError(400, "bad_request", "Плохой Content-Length")
        if length > limit:
            raise ApiError(413, "too_large", "Слишком большое тело запроса")
        raw = b""
        while len(raw) < length:
            block = self.read_body(length - len(raw))
            if not block:
                raise ApiError(400, "incomplete", "Тело пришло не целиком")
            raw += block
        try:
            body = json.loads(raw.decode("utf-8") or "{}")
        except (UnicodeDecodeError, ValueError) as e:
            raise ApiError(400, "bad_request", "Тело — не JSON") from e
        if not isinstance(body, dict):
            raise ApiError(400, "bad_request", "Тело — не JSON-объект")
        return body

    def check_origin(self):
        origin = self.headers.get("Origin")
        if not origin or origin not in self.app.cfg.admin_origins:
            raise ApiError(403, "forbidden", "Запрос не со страницы модерации")

    # public

    def h_downloads(self):
        body = self.read_json(limit=1024)
        self.app.add_download(body.get("id"), body.get("client"))
        self.send_json(204)

    def h_upload(self):
        self.send_json(201, self.app.upload(self.query, self.headers, self.read_body, self.client_ip()))

    def h_uploads(self):
        self.send_json(200, self.app.client_uploads(self.query.get("client")))

    # admin

    def h_admin_uploads(self):
        statuses = [s for s in (self.query.get("status") or "").split(",") if s]
        if any(s not in STATUSES for s in statuses):
            raise ApiError(400, "bad_request", "Неизвестный статус")
        self.send_json(200, self.app.admin_uploads(statuses))

    def h_admin_items(self):
        self.send_json(200, self.app.admin_items())

    def h_approve(self, upload_id):
        self.send_json(202, self.app.approve(upload_id, self.read_json()))

    def h_reject(self, upload_id):
        self.send_json(200, self.app.reject(upload_id, self.read_json()))

    def h_reject_ip(self):
        self.send_json(200, self.app.reject_ip(self.read_json()))

    def h_edit_item(self, item_id):
        self.send_json(200, self.app.edit_item(item_id, self.read_json()))

    def h_delete_item(self, item_id):
        self.app.delete_item(item_id)
        self.send_json(204)


class Server(http.server.ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 64

    def __init__(self, addr, app, admin):
        self.app, self.admin = app, admin
        super().__init__(addr, Handler)


def serve(app):
    servers = [Server(app.cfg.public_addr, app, admin=False), Server(app.cfg.admin_addr, app, admin=True)]
    for s in servers:
        threading.Thread(target=s.serve_forever, name=f"http-{s.server_address[1]}", daemon=True).start()
    return servers


def parse_addr(value):
    host, _, port = value.rpartition(":")
    return host or "127.0.0.1", int(port)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--data", default="/var/lib/wallpapers")
    p.add_argument("--official", default="/var/www/wallpapers/official/official.json")
    p.add_argument("--public", default="127.0.0.1:8090", help="public listener host:port")
    p.add_argument("--admin", default="127.0.0.1:8091", help="moderation listener host:port")
    p.add_argument("--admin-origin", action="append", default=[],
                   help="Origin of the moderation page, e.g. http://192.168.3.33:8080 (repeatable)")
    args = p.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(threadName)s %(message)s")
    cfg = Config(data=pathlib.Path(args.data), official=pathlib.Path(args.official),
                 public_addr=parse_addr(args.public), admin_addr=parse_addr(args.admin),
                 admin_origins=tuple(args.admin_origin))
    if not cfg.admin_origins:
        log.warning("no --admin-origin: moderation changes are refused")
    app = App(cfg)
    app.start()
    servers = serve(app)
    stop = threading.Event()
    signal.signal(signal.SIGHUP, lambda *_: app.request_rebuild(now=True))
    signal.signal(signal.SIGTERM, lambda *_: stop.set())
    signal.signal(signal.SIGINT, lambda *_: stop.set())
    log.info("listening: public %s:%d, admin %s:%d", *cfg.public_addr, *cfg.admin_addr)
    while not stop.wait(3600):
        pass
    for s in servers:
        s.shutdown()
    app.stop()


if __name__ == "__main__":
    main()
