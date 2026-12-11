"""Tests for wallpapers_api: python3 -m unittest -v server/api/test_wallpapers_api.py (needs ffmpeg/ffprobe)."""
import hashlib
import http.client
import json
import pathlib
import shutil
import socket
import sqlite3
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import uuid
import zlib

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import wallpapers_api as api

ORIGIN = "http://admin.test:8080"


def ff(*args):
    subprocess.run(["ffmpeg", "-v", "error", "-y", *args], check=True)


def probe(path):
    out = subprocess.run(["ffprobe", "-v", "error", "-show_entries",
                          "stream=codec_type,codec_name,width,height:format_tags", "-of", "json", str(path)],
                         check=True, capture_output=True, text=True).stdout
    return json.loads(out)


def frames(path):
    """MD5 of every decoded frame."""
    out = subprocess.run(["ffmpeg", "-v", "error", "-i", str(path), "-map", "0:v:0", "-f", "framemd5", "-"],
                         check=True, capture_output=True, text=True).stdout
    return [ln.rsplit(",", 1)[1].strip() for ln in out.splitlines() if ln and not ln.startswith("#")]


def packets(path):
    """MD5 of every coded video packet."""
    out = subprocess.run(["ffprobe", "-v", "error", "-select_streams", "v", "-show_packets", "-show_data_hash", "MD5",
                          "-show_entries", "packet=data_hash", "-of", "csv=p=0", str(path)],
                         check=True, capture_output=True, text=True).stdout
    return out.split()


def mean_rgb(path, vf=None):
    """The average colour of the first frame (after the vf filters) as (r, g, b)."""
    chain = (vf + "," if vf else "") + "scale=1:1:flags=area"
    out = subprocess.run(["ffmpeg", "-v", "error", "-i", str(path), "-frames:v", "1", "-vf", chain, "-f", "rawvideo",
                          "-pix_fmt", "rgb24", "-"], check=True, capture_output=True).stdout
    return tuple(out[:3])


def halves(size, *out):
    """Pictures or a 1 s video: the left half red, the right half blue."""
    w, h = size.split("x")
    src = f"color=red:s={size}:d=1,drawbox=x={int(w) // 2}:y=0:w={int(w) // 2}:h={h}:color=blue:t=fill"
    ff("-f", "lavfi", "-i", src, *out)


def png_bytes(w=1920, h=720, colour=2, extra=(), seed=0):
    """A pixel-art PNG (8x8 blocks) with only IHDR, IDAT and IEND, plus the extra (type, data) chunks after IHDR."""
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    channels = {2: 3, 6: 4}[colour]
    palette = [bytes([(37 * i + 11 * seed) % 256, (91 * i) % 256, (53 * i + seed) % 256, 255][:channels]) * 8
               for i in range(7)]
    rows = [b"\0" + b"".join(palette[(x + 3 * (y // 8)) % 7] for x in range(w // 8)) for y in range(h)]
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, colour, 0, 0, 0))
            + b"".join(chunk(k, d) for k, d in extra) + chunk(b"IDAT", zlib.compress(b"".join(rows)))
            + chunk(b"IEND", b""))


def exif(orientation):
    """An APP1 Exif segment with only the Orientation tag."""
    tiff = b"MM\0\x2a" + struct.pack(">IH", 8, 1) + struct.pack(">HHIHH", 0x0112, 3, 1, orientation, 0) + b"\0" * 4
    payload = b"Exif\0\0" + tiff
    return b"\xff\xe1" + struct.pack(">H", len(payload) + 2) + payload


def with_jpeg_segments(jpeg, *segments):
    """The JPEG with segments inserted right after SOI."""
    return jpeg[:2] + b"".join(segments) + jpeg[2:]


class ApiTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = pathlib.Path(tempfile.mkdtemp(prefix="wallpapers-api-test-"))
        m = cls.media = cls.tmp / "media"
        m.mkdir()
        # portrait video with audio and metadata: must come out 1920x720, silent, without the title tag
        ff("-f", "lavfi", "-i", "testsrc=size=360x640:rate=15", "-f", "lavfi", "-i", "sine=frequency=440",
           "-t", "2", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest",
           "-metadata", "title=secret", str(m / "v.mp4"))
        ff("-f", "lavfi", "-i", "testsrc2=size=320x240:rate=10", "-t", "3", "-c:v", "libx264", "-pix_fmt",
           "yuv420p", str(m / "long.mp4"))
        ff("-f", "lavfi", "-i", "testsrc=size=400x300", "-frames:v", "1", str(m / "a.png"))
        ff("-f", "lavfi", "-i", "smptebars=size=640x480", "-frames:v", "1", str(m / "b.jpg"))
        ff("-f", "lavfi", "-i", "rgbtestsrc=size=500x250", "-frames:v", "1", "-c:v", "libwebp", str(m / "c.webp"))
        (m / "list.m3u8").write_text("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\nfile:///etc/passwd\n#EXT-X-ENDLIST\n")
        (m / "text.mp4").write_bytes(b"not a video at all\n" * 100)
        for i in range(6):  # distinct small pictures for the per-address limits
            ff("-f", "lavfi", "-i", f"testsrc=size={200 + i}x100", "-frames:v", "1", str(m / f"p{i}.png"))

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.tmp, ignore_errors=True)

    def setUp(self):
        self.dir = pathlib.Path(tempfile.mkdtemp(prefix="run-", dir=self.tmp))
        self.catalog_sha = hashlib.sha256((self.media / "b.jpg").read_bytes()).hexdigest()
        self.cfg = api.Config(data=self.dir / "data", public_addr=("127.0.0.1", 0),
                              admin_addr=("127.0.0.1", 0), admin_origins=(ORIGIN,), max_video=2 * api.MiB,
                              max_image=1 * api.MiB, max_duration=2.5, per_client=2, queue_items=4,
                              queue_bytes=20 * api.MiB, min_free=0, rebuild_interval=0.3, read_timeout=5,
                              per_ip=100)
        self.app = api.App(self.cfg)
        self.seed()
        self.app.start()
        self.servers = api.serve(self.app)
        self.pub = self.servers[0].server_address[1]
        self.adm = self.servers[1].server_address[1]
        self.client = str(uuid.uuid4())

    def tearDown(self):
        for s in self.servers:
            s.shutdown()
            s.server_close()
        self.app.stop()

    # ---------- helpers ----------

    def seed(self):
        """Two tag groups, two tags and two wallpapers already in the catalog."""
        db = self.app.store
        for n, (gid, title) in enumerate((("season", "Сезон"), ("time", "Время"))):
            db.run("INSERT INTO tag_groups (id, title, pos) VALUES (?, ?, ?)", (gid, title, n))
        for tid, title, grp in (("winter", "Зима", "season"), ("night", "Ночь", "time")):
            db.run("INSERT INTO tags (id, title, grp, pos) VALUES (?, ?, ?, 0)", (tid, title, grp))
        for row in (("winter-old", "image", "Старая", '["winter"]', "jpg", None, self.catalog_sha,
                     "2026-01-01T00:00:00Z"),
                    ("winter-new", "video", "Новая", '["night"]', "mp4", 20.0, "0" * 64, "2026-02-01T00:00:00Z")):
            db.run("INSERT INTO items (id, upload, type, title, description, tags, ext, width, height, duration, size, "
                   "sha256, added) VALUES (?, NULL, ?, ?, '', ?, ?, 1920, 720, ?, 10, ?, ?)", row)

    def req(self, port, method, path, body=None, headers=None):
        c = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
        if isinstance(body, (dict, list)):
            body = json.dumps(body).encode()
            headers = {"Content-Type": "application/json", **(headers or {})}
        c.request(method, path, body=body, headers=headers or {})
        r = c.getresponse()
        data = r.read()
        c.close()
        return r.status, (json.loads(data) if data else None)

    def upload(self, name, ctype, client=None, title="Тест", tags="winter,bogus", ip=None, data=None):
        q = api.urllib.parse.urlencode({"client": client or self.client, "title": title, "tags": tags,
                                        "name": "../../" + name})
        headers = {"Content-Type": ctype, **({"X-Real-IP": ip} if ip else {})}
        body = data if data is not None else (self.media / name).read_bytes()
        return self.req(self.pub, "POST", f"/api/uploads?{q}", body, headers)

    def admin(self, method, path, body=None, origin=ORIGIN):
        headers = {"Origin": origin} if origin else {}
        return self.req(self.adm, method, path, body, headers)

    def raw(self, port, head, body=b"", shut=False):
        s = socket.create_connection(("127.0.0.1", port), timeout=10)
        s.sendall(head.encode() + body)
        if shut:
            s.shutdown(socket.SHUT_WR)
        data = b""
        while chunk := s.recv(65536):
            data += chunk
        s.close()
        return int(data.split(b" ", 2)[1])

    def catalog(self):
        return json.loads((self.app.public / "catalog.json").read_text())

    def wait_status(self, upload_id, statuses=("approved", "failed"), timeout=60):
        """The upload row once its status is one of statuses; an approved one also waits for its item in
        catalog.json, which the worker rebuilds after committing the status."""
        end = time.time() + timeout
        while time.time() < end:
            _, j = self.admin("GET", "/api/admin/uploads")
            row = next(u for u in j["uploads"] if u["id"] == upload_id)
            if row["status"] in statuses and (
                    row["status"] != "approved" or row["item"] in [i["id"] for i in self.catalog()["items"]]):
                return row
            time.sleep(0.2)
        self.fail(f"{upload_id} stuck in {row['status']}")

    def approve(self, upload_id, **body):
        body = {"title": "Одобрено", "description": "Описание", "tags": ["night"], **body}
        st, j = self.admin("POST", f"/api/admin/uploads/{upload_id}/approve", body)
        self.assertEqual(st, 202, j)
        return self.wait_status(upload_id)

    # ---------- public listener ----------

    def test_public_listener_has_only_three_routes(self):
        for method, path in (("GET", "/api/admin/uploads"), ("GET", "/api/admin/items"),
                             ("POST", "/api/admin/uploads/up-0123456789abcdef/approve"),
                             ("DELETE", "/api/admin/items/u-01234567"), ("GET", "/catalog.json"),
                             ("GET", "/api/downloads"), ("PUT", "/api/uploads"), ("GET", "/")):
            st, j = self.req(self.pub, method, path, b"{}" if method != "GET" else None)
            self.assertEqual(st, 404, (method, path))
            self.assertEqual(j["error"], "not_found")
        st, _ = self.req(self.adm, "GET", "/api/uploads?client=" + self.client)
        self.assertEqual(st, 404)

    # ---------- uploads ----------

    def test_upload_lists_only_own(self):
        st, j = self.upload("a.png", "image/png")
        self.assertEqual(st, 201, j)
        self.assertRegex(j["id"], r"^up-[0-9a-f]{16}$")
        self.assertEqual(j["status"], "pending")
        st, mine = self.req(self.pub, "GET", f"/api/uploads?client={self.client}")
        self.assertEqual([(u["id"], u["type"], u["status"]) for u in mine["uploads"]], [(j["id"], "image", "pending")])
        _, other = self.req(self.pub, "GET", f"/api/uploads?client={uuid.uuid4()}")
        self.assertEqual(other["uploads"], [])
        self.assertEqual(self.req(self.pub, "GET", "/api/uploads?client=nope")[0], 400)
        _, adm = self.admin("GET", "/api/admin/uploads?status=pending")
        row = adm["uploads"][0]
        self.assertEqual(row["name"], "a.png")  # path parts from the client are dropped
        self.assertEqual(row["tags"], ["winter"])  # unknown tags are dropped
        self.assertEqual((row["width"], row["height"]), (400, 300))
        self.assertEqual(row["file"], f"incoming/{j['id']}.png")
        self.assertTrue((self.app.incoming / f"{j['id']}.png").is_file())

    def test_raw_utf8_query(self):
        title = "Мой-двор"
        q = f"/api/uploads?client={self.client}&title={title}".encode()
        body = (self.media / "a.png").read_bytes()
        s = socket.create_connection(("127.0.0.1", self.pub), timeout=10)
        s.sendall(b"POST " + q + b" HTTP/1.1\r\nHost: x\r\nContent-Type: image/png\r\nConnection: close\r\n"
                  + f"Content-Length: {len(body)}\r\n\r\n".encode() + body)
        while s.recv(65536):
            pass
        s.close()
        _, mine = self.req(self.pub, "GET", f"/api/uploads?client={self.client}")
        self.assertEqual(mine["uploads"][0]["title"], title)

    def test_upload_bad_params(self):
        self.assertEqual(self.upload("a.png", "image/png", client="x")[0], 400)
        self.assertEqual(self.upload("a.png", "image/png", title="   ")[0], 400)
        self.assertEqual(self.upload("a.png", "image/png", title="я" * 61)[0], 400)
        self.assertEqual(self.upload("a.png", "image/png", title="я" * 60)[0], 201)

    def test_upload_length_and_size_limits(self):
        q = f"/api/uploads?client={self.client}&title=t"
        st = self.raw(self.pub, f"POST {q} HTTP/1.1\r\nHost: x\r\nContent-Type: image/png\r\n\r\n", shut=True)
        self.assertEqual(st, 411)
        st = self.raw(self.pub, f"POST {q} HTTP/1.1\r\nHost: x\r\nContent-Type: image/png\r\n"
                                "Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n", shut=True)
        self.assertEqual(st, 411)
        # the client gives up after the headers: the answer comes from them alone
        st = self.raw(self.pub, f"POST {q} HTTP/1.1\r\nHost: x\r\nContent-Type: image/png\r\n"
                                f"Content-Length: {api.MiB + 1}\r\n\r\n", shut=True)
        self.assertEqual(st, 413)
        st = self.raw(self.pub, f"POST {q} HTTP/1.1\r\nHost: x\r\nContent-Type: video/mp4\r\n"
                                f"Content-Length: {2 * api.MiB + 1}\r\n\r\n", shut=True)
        self.assertEqual(st, 413)
        st = self.raw(self.pub, f"POST {q} HTTP/1.1\r\nHost: x\r\nContent-Type: text/plain\r\n"
                                "Content-Length: 10\r\n\r\n", shut=True)
        self.assertEqual(st, 415)
        # a refused body that is sent in full is read to the end, so a proxy gets the answer, not a reset
        c = http.client.HTTPConnection("127.0.0.1", self.pub, timeout=30)
        c.request("POST", q, body=b"\0" * (api.MiB + 1), headers={"Content-Type": "image/png"})
        r = c.getresponse()
        self.assertEqual((r.status, json.loads(r.read())["error"]), (413, "too_large"))
        self.assertIsNone(r.getheader("Connection"))
        c.request("GET", f"/api/uploads?client={self.client}")  # same keep-alive connection
        self.assertEqual(c.getresponse().status, 200)
        c.close()

    def test_incomplete_upload_leaves_nothing(self):
        q = f"/api/uploads?client={self.client}&title=t"
        st = self.raw(self.pub, f"POST {q} HTTP/1.1\r\nHost: x\r\nContent-Type: image/png\r\n"
                                "Content-Length: 5000\r\n\r\n", b"x" * 100, shut=True)
        self.assertEqual(st, 400)
        self.assertEqual(list(self.app.incoming.iterdir()), [])
        self.assertEqual(self.app.inflight, {})
        self.assertEqual(self.app.inflight_bytes, 0)

    def test_upload_content_is_checked(self):
        cases = [("text.mp4", "video/mp4"), ("list.m3u8", "video/mp4"), ("a.png", "video/mp4"),
                 ("a.png", "image/jpeg"), ("b.jpg", "image/png"), ("c.webp", "image/png"), ("v.mp4", "image/png")]
        for name, ctype in cases:
            st, j = self.upload(name, ctype)
            self.assertEqual(st, 415, (name, ctype, j))
        self.assertEqual(list(self.app.incoming.iterdir()), [])
        self.assertEqual(self.upload("long.mp4", "video/mp4")[0], 413)  # 3 s > max_duration 2.5 s

    def test_production_limits(self):
        defaults = api.Config()
        for f in ("max_video", "max_image", "max_duration", "max_video_side", "max_video_short_side",
                  "max_video_pixels"):
            setattr(self.app.cfg, f, getattr(defaults, f))
        self.app.cfg.queue_bytes = defaults.queue_bytes
        self.app.cfg.per_client = self.app.cfg.queue_items = 100
        q = f"/api/uploads?client={self.client}&title=t"

        def headers_only(ctype, length):
            return self.raw(self.pub, f"POST {q} HTTP/1.1\r\nHost: x\r\nContent-Type: {ctype}\r\n"
                                      f"Content-Length: {length}\r\n\r\n", shut=True)

        # sizes are judged by Content-Length alone; a body within the limit is awaited and then found incomplete
        self.assertEqual(headers_only("video/mp4", 100 * api.MiB + 1), 413)
        self.assertEqual(headers_only("video/mp4", 100 * api.MiB), 400)
        self.assertEqual(headers_only("image/png", 15 * api.MiB + 1), 413)
        self.assertEqual(headers_only("image/png", 15 * api.MiB), 400)
        # a 1920x1080 frame in either orientation, by the longer and by the shorter side
        frames = {(1920, 1080): 201, (1080, 1920): 201, (1920, 1081): 413, (1081, 1920): 413, (1922, 1080): 413,
                  (1080, 1922): 413}
        for (w, h), want in frames.items():
            path = self.dir / f"f{w}x{h}.mp4"
            ff("-f", "lavfi", "-i", f"testsrc=size={w}x{h}:rate=5", "-t", "0.4", "-c:v", "libx264",
               "-pix_fmt", "yuv444p", "-preset", "ultrafast", str(path))
            st, j = self.upload(path.name, "video/mp4", data=path.read_bytes())
            self.assertEqual(st, want, (w, h, j))
            if want == 413:
                self.assertEqual((j["error"], j["message"]), ("too_large", "Кадр больше 1920×1080"))
        for seconds, want in ((299, 201), (301, 413)):
            path = self.dir / f"d{seconds}.mp4"
            ff("-f", "lavfi", "-i", "testsrc2=size=320x240:rate=1", "-t", str(seconds), "-c:v", "libx264",
               "-pix_fmt", "yuv420p", "-preset", "ultrafast", str(path))
            st, j = self.upload(path.name, "video/mp4", data=path.read_bytes())
            self.assertEqual(st, want, (seconds, j))
            if want == 413:
                self.assertEqual((j["error"], j["message"]), ("too_large", "Ролик длиннее 5 мин"))

    def test_duplicates(self):
        st, j = self.upload("a.png", "image/png")
        self.assertEqual(st, 201)
        self.assertEqual(self.upload("a.png", "image/png", client=str(uuid.uuid4()))[0], 409)
        self.assertEqual(self.upload("b.jpg", "image/jpeg")[0], 409)  # same sha256 as a catalog item
        self.assertEqual(self.admin("POST", f"/api/admin/uploads/{j['id']}/reject", {"reason": "нет"})[0], 200)
        self.assertEqual(self.upload("a.png", "image/png")[0], 201)

    def test_queue_limits(self):
        self.assertEqual(self.upload("a.png", "image/png")[0], 201)
        self.assertEqual(self.upload("v.mp4", "video/mp4")[0], 201)
        st, j = self.upload("c.webp", "image/webp")
        self.assertEqual((st, j["error"]), (429, "too_many"))  # per_client = 2
        self.assertEqual(self.upload("c.webp", "image/webp", client=str(uuid.uuid4()))[0], 201)
        self.assertEqual(self.upload("long.mp4", "video/mp4", client=str(uuid.uuid4()))[0], 413)
        ff("-f", "lavfi", "-i", "testsrc=size=200x100", "-frames:v", "1", str(self.dir / "d.png"))
        shutil.copy(self.dir / "d.png", self.media / "d.png")
        self.assertEqual(self.upload("d.png", "image/png", client=str(uuid.uuid4()))[0], 201)
        ff("-f", "lavfi", "-i", "testsrc=size=210x100", "-frames:v", "1", str(self.media / "e.png"))
        st, j = self.upload("e.png", "image/png", client=str(uuid.uuid4()))
        self.assertEqual((st, j["error"]), (429, "queue_full"))  # queue_items = 4

    def test_per_address_limit(self):
        self.app.cfg.per_ip = 2
        self.app.cfg.queue_items = 50
        up = lambda i, ip: self.upload(f"p{i}.png", "image/png", client=str(uuid.uuid4()), ip=ip)
        self.assertEqual(up(0, "203.0.113.7")[0], 201)
        self.assertEqual(up(1, "203.0.113.7")[0], 201)
        st, j = up(2, "203.0.113.7")  # a fresh client from the same address does not help
        self.assertEqual((st, j["error"]), (429, "too_many"))
        self.assertEqual(up(2, "::ffff:203.0.113.8")[0], 201)  # IPv4-mapped counts as IPv4
        # IPv6 is counted by /64
        self.assertEqual(up(3, "2001:db8:1:2::1")[0], 201)
        self.assertEqual(up(4, "2001:db8:1:2:ffff::2")[0], 201)
        self.assertEqual(up(5, "2001:db8:1:2::3")[0], 429)
        self.assertEqual(up(5, "2001:db8:1:3::1")[0], 201)
        _, adm = self.admin("GET", "/api/admin/uploads?status=pending")
        ips = sorted(u["ip"] for u in adm["uploads"])
        self.assertEqual(ips, ["2001:db8:1:2::/64", "2001:db8:1:2::/64", "2001:db8:1:3::/64",
                               "203.0.113.7", "203.0.113.7", "203.0.113.8"])
        # moderation: everything pending from one address goes at once
        self.assertEqual(self.admin("POST", "/api/admin/uploads/reject-ip", {"ip": "203.0.113.7"}, origin=None)[0],
                         403)
        self.assertEqual(self.admin("POST", "/api/admin/uploads/reject-ip", {"ip": 5})[0], 400)
        st, j = self.admin("POST", "/api/admin/uploads/reject-ip", {"ip": "203.0.113.7", "reason": "Спам"})
        self.assertEqual((st, j), (200, {"ip": "203.0.113.7", "rejected": 2}))
        _, adm = self.admin("GET", "/api/admin/uploads?status=rejected")
        self.assertEqual([(u["ip"], u["reason"]) for u in adm["uploads"]], [("203.0.113.7", "Спам")] * 2)
        self.assertEqual(len(list(self.app.incoming.iterdir())), 4)
        self.assertEqual(up(2, "203.0.113.7")[0], 409)  # p2.png is still pending from .8
        self.assertEqual(up(0, "203.0.113.7")[0], 201)

    def test_no_space(self):
        self.app.cfg.min_free = 1 << 60
        st, j = self.upload("a.png", "image/png")
        self.assertEqual((st, j["error"]), (507, "no_space"))

    def test_image_bombs_refused_by_header(self):
        def png(w, h, tail=b""):
            def chunk(t, d):
                return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d))
            return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0))
                    + chunk(b"IDAT", zlib.compress(b"\0" * 1000)) + chunk(b"IEND", b"") + tail)

        def riff(*chunks):
            body = b"WEBP" + b"".join(k + struct.pack("<I", len(d)) + d + b"\0" * (len(d) & 1) for k, d in chunks)
            return b"RIFF" + struct.pack("<I", len(body)) + body

        vp8x = b"\x10\0\0\0" + (99).to_bytes(3, "little") + (99).to_bytes(3, "little")
        vp8l = lambda w, h: b"\x2f" + struct.pack("<I", (w - 1) | (h - 1) << 14) + b"\0" * 20
        sof = b"\xff\xc2\x00\x11\x08" + struct.pack(">HH", 20000, 20000) + b"\x03" + b"\x01\x22\x00" * 3
        jpeg = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00" + sof + b"\0" * 500
        self.app.cfg.ffprobe = "false"  # never reached: the header alone decides
        cases = [("image/png", png(20000, 20000)), ("image/png", png(9000, 9000)),  # side / area
                 ("image/png", (self.media / "a.png").read_bytes() + png(16000, 16000)),  # second picture
                 ("image/jpeg", jpeg),
                 ("image/jpeg", (self.media / "b.jpg").read_bytes() + jpeg),
                 ("image/webp", riff((b"VP8L", vp8l(16383, 16383)))),
                 ("image/webp", riff((b"VP8X", vp8x), (b"VP8L", vp8l(16000, 9000))))]  # canvas lies
        for ctype, data in cases:
            st, j = self.upload("bomb", ctype, data=data)
            self.assertEqual((st, j["error"]), (413, "too_large"), ctype)
        st, j = self.upload("bomb", "image/png", data=b"\x89PNG\r\n\x1a\n" + b"\0" * 100)
        self.assertEqual((st, j["error"]), (415, "unsupported_type"))
        self.assertEqual(list(self.app.incoming.iterdir()), [])
        self.app.cfg.ffprobe = "ffprobe"
        self.assertEqual(self.upload("a.png", "image/png")[0], 201)

    def test_image_sizes_of_real_files(self):
        # sets: depending on its version libwebp writes an extended file, whose VP8X canvas repeats the frame size
        sizes = {n: set(api.image_sizes(self.media / n, d)) for n, d in
                 (("a.png", "png_pipe"), ("b.jpg", "jpeg_pipe"), ("c.webp", "webp_pipe"))}
        self.assertEqual(sizes, {"a.png": {(400, 300)}, "b.jpg": {(640, 480)}, "c.webp": {(500, 250)}})
        ff("-f", "lavfi", "-i", "testsrc=size=333x111", "-frames:v", "1", "-c:v", "libwebp", "-lossless", "1",
           str(self.dir / "l.webp"))
        self.assertEqual(set(api.image_sizes(self.dir / "l.webp", "webp_pipe")), {(333, 111)})

    @unittest.skipUnless(shutil.which("prlimit"), "prlimit (util-linux) caps the address space on Linux only")
    def test_decoder_out_of_memory_is_a_refusal(self):
        self.app.cfg.probe_memory = 8 * api.MiB
        st, j = self.upload("a.png", "image/png")
        self.assertEqual((st, j["error"]), (415, "unsupported_type"))
        self.app.cfg.probe_memory = 512 * api.MiB
        self.assertEqual(self.upload("a.png", "image/png")[0], 201)

    def test_slow_body_hits_the_deadline(self):
        self.app.cfg.body_grace = 1.0  # 5000 bytes at 64 KiB/s add next to nothing
        q = f"/api/uploads?client={self.client}&title=t"
        s = socket.create_connection(("127.0.0.1", self.pub), timeout=10)
        s.sendall(f"POST {q} HTTP/1.1\r\nHost: x\r\nContent-Type: image/png\r\nContent-Length: 5000\r\n\r\n".encode())
        t0, data = time.monotonic(), b""
        s.setblocking(False)
        while time.monotonic() - t0 < 6 and b"\r\n\r\n" not in data:
            try:
                s.send(b"x")  # every read succeeds, each well within read_timeout
            except OSError:
                pass
            time.sleep(0.2)
            try:
                data += s.recv(65536)
            except BlockingIOError:
                pass
            except OSError:
                break
        elapsed = time.monotonic() - t0
        s.close()
        self.assertTrue(data.startswith(b"HTTP/1.1 400"), data[:100])
        self.assertIn(b"Connection: close", data)
        self.assertLess(elapsed, 3)
        self.assertEqual(self.app.inflight, {})
        self.assertEqual(list(self.app.incoming.iterdir()), [])
        for _ in range(3):  # all upload slots are free again
            self.assertTrue(self.app.slots.acquire(blocking=False))
        for _ in range(3):
            self.app.slots.release()

    def test_bad_content_length(self):
        q = f"/api/uploads?client={self.client}&title=t"
        for value in (b"\xb2", b"\xd9\xa3", b"9" * 5000, b"-1", b"1e3"):
            head = (f"POST {q} HTTP/1.1\r\nHost: x\r\nContent-Type: image/png\r\n".encode()
                    + b"Content-Length: " + value + b"\r\n\r\n")
            for path_head in (head, head.replace(q.encode(), b"/api/downloads")):
                s = socket.create_connection(("127.0.0.1", self.pub), timeout=10)
                s.sendall(path_head)
                s.shutdown(socket.SHUT_WR)
                data = b""
                while chunk := s.recv(65536):
                    data += chunk
                s.close()
                self.assertTrue(data.startswith(b"HTTP/1.1 400"), (value[:10], data[:60]))

    # ---------- moderation ----------

    def test_csrf(self):
        _, j = self.upload("a.png", "image/png")
        path = f"/api/admin/uploads/{j['id']}/approve"
        body = {"title": "x", "description": "", "tags": []}
        self.assertEqual(self.admin("POST", path, body, origin=None)[0], 403)
        self.assertEqual(self.admin("POST", path, body, origin="https://evil.example")[0], 403)
        self.assertEqual(self.admin("POST", path.replace("approve", "reject"), {}, origin=None)[0], 403)
        self.assertEqual(self.admin("DELETE", "/api/admin/items/u-01234567", origin=None)[0], 403)
        self.assertEqual(self.admin("GET", "/api/admin/uploads", origin=None)[0], 200)
        self.assertEqual(self.wait_status(j["id"], ("pending",))["status"], "pending")

    def test_approve_video(self):
        _, j = self.upload("v.mp4", "video/mp4")
        src = self.app.incoming / f"{j['id']}.mp4"
        self.assertTrue(src.is_file())
        st, bad = self.admin("POST", f"/api/admin/uploads/{j['id']}/approve",
                             {"title": "x", "description": "", "tags": ["bogus"]})
        self.assertEqual(st, 400, bad)
        row = self.approve(j["id"], title="  Ночной\tтест  ")
        self.assertEqual(row["status"], "approved", row)
        item_id = row["item"]
        self.assertRegex(item_id, r"^w-[0-9a-f]{8}$")
        self.assertFalse(src.exists())
        cat = self.catalog()
        self.assertEqual(cat["format"], 3)
        it = next(i for i in cat["items"] if i["id"] == item_id)
        self.assertEqual((it["type"], it["title"], it["tags"]), ("video", "Ночной тест", ["night"]))
        self.assertNotIn("source", it)
        self.assertEqual((it["file"], it["poster"]), (f"files/{item_id}.mp4", f"posters/{item_id}.jpg"))
        f = self.app.public / it["file"]
        self.assertEqual((it["size"], it["sha256"]), (f.stat().st_size, hashlib.sha256(f.read_bytes()).hexdigest()))
        self.assertEqual(it["downloads"], 0)
        self.assertGreater(it["duration"], 1.5)
        p = probe(f)
        self.assertEqual([(s["codec_type"], s["codec_name"], s["width"], s["height"]) for s in p["streams"]],
                         [("video", "h264", 1920, 720)])
        self.assertNotIn(b"secret", f.read_bytes())
        pp = probe(self.app.public / it["poster"])["streams"][0]
        self.assertEqual((pp["width"], pp["height"]), (960, 360))
        _, mine = self.req(self.pub, "GET", f"/api/uploads?client={self.client}")
        self.assertEqual((mine["uploads"][0]["status"], mine["uploads"][0]["item"]), ("approved", item_id))
        self.assertEqual(self.admin("POST", f"/api/admin/uploads/{j['id']}/approve",
                                    {"title": "x", "description": "", "tags": []})[0], 409)
        self.assertEqual(self.upload("v.mp4", "video/mp4")[0], 409)  # the approved source is still a duplicate

    def test_approve_images(self):
        for name, ctype, ext in (("a.png", "image/png", "png"), ("b.jpg", "image/jpeg", "jpg"),
                                 ("c.webp", "image/webp", "jpg")):
            with self.subTest(name=name):
                if name == "b.jpg":
                    ff("-f", "lavfi", "-i", "testsrc2=size=640x480", "-frames:v", "1",
                       str(self.media / "b2.jpg"))
                    name = "b2.jpg"
                st, j = self.upload(name, ctype, client=str(uuid.uuid4()))
                self.assertEqual(st, 201, j)
                row = self.approve(j["id"])
                self.assertEqual(row["status"], "approved", row)
                it = next(i for i in self.catalog()["items"] if i["id"] == row["item"])
                self.assertEqual(it["type"], "image")
                self.assertNotIn("duration", it)
                self.assertTrue(it["file"].endswith("." + ext))
                s = probe(self.app.public / it["file"])["streams"][0]
                self.assertEqual((s["codec_name"], s["width"], s["height"]),
                                 ("png" if ext == "png" else "mjpeg", 1920, 720))

    # ---------- crop frame ----------

    def upload_crop(self, name, ctype, crop, data=None):
        q = api.urllib.parse.urlencode({"client": str(uuid.uuid4()), "title": "Рамка", "name": name, "crop": crop})
        body = data if data is not None else (self.dir / name).read_bytes()
        return self.req(self.pub, "POST", f"/api/uploads?{q}", body, {"Content-Type": ctype})

    def pending(self, upload_id):
        _, j = self.admin("GET", "/api/admin/uploads")
        return next(u for u in j["uploads"] if u["id"] == upload_id)

    def test_crop_frame_is_checked_against_the_displayed_frame(self):
        shutil.copy(self.media / "a.png", self.dir / "a.png")  # 400x300
        for crop, why in (("0,0,400,160", "8:3"), ("1,0,400,150", "за кадр"), ("0,151,400,150", "за кадр"),
                          ("0,0,80,30", "меньше"), ("0,0,400", "crop="), ("-1,0,400,150", "crop=")):
            st, j = self.upload_crop("a.png", "image/png", crop)
            self.assertEqual((st, j["error"]), (400, "bad_request"), crop)
            self.assertIn(why, j["message"], crop)
        st, j = self.upload_crop("a.png", "image/png", "0,150,400,150")
        self.assertEqual(st, 201, j)
        u = self.pending(j["id"])
        self.assertEqual((u["width"], u["height"], u["crop"]), (400, 300, [0, 150, 400, 150]))
        # within a pixel of 8:3 passes: the page rounds the frame to whole pixels
        _, j = self.upload_crop("b.png", "image/png", "0,0,401,150", data=png_bytes(800, 600, seed=3))
        self.assertEqual(self.pending(j["id"])["crop"], [0, 0, 401, 150])
        # the whole frame is no crop at all
        _, j = self.upload_crop("w.png", "image/png", "0,0,480,180", data=png_bytes(480, 180, seed=4))
        self.assertIsNone(self.pending(j["id"])["crop"])
        # no crop parameter: centre crop later
        _, j = self.upload_crop("n.png", "image/png", "", data=png_bytes(800, 600, seed=5))
        self.assertIsNone(self.pending(j["id"])["crop"])

    def test_crop_frame_of_a_turned_video_and_jpeg(self):
        ff("-f", "lavfi", "-i", "testsrc=size=400x300:rate=10", "-t", "1", "-c:v", "libx264", "-pix_fmt", "yuv420p",
           str(self.dir / "flat.mp4"))
        ff("-display_rotation", "90", "-i", str(self.dir / "flat.mp4"), "-c", "copy", str(self.dir / "turned.mp4"))
        st, j = self.upload_crop("turned.mp4", "video/mp4", "0,0,400,150")
        self.assertEqual((st, j["error"]), (400, "bad_request"))  # 400 wide does not fit the turned 300x400
        st, j = self.upload_crop("turned.mp4", "video/mp4", "0,288,300,112")
        self.assertEqual(st, 201, j)
        u = self.pending(j["id"])
        self.assertEqual((u["width"], u["height"], u["crop"]), (300, 400, [0, 288, 300, 112]))
        rotated = with_jpeg_segments((self.media / "b.jpg").read_bytes(), exif(6))  # 640x480 turned to 480x640
        st, j = self.upload_crop("r.jpg", "image/jpeg", "0,0,480,180", data=rotated)
        self.assertEqual(st, 201, j)
        self.assertEqual((self.pending(j["id"])["width"], self.pending(j["id"])["height"]), (480, 640))

    def test_approved_crop_frame_is_what_is_cut(self):
        halves("800x600", "-frames:v", "1", str(self.dir / "h.png"))
        halves("800x600", "-frames:v", "1", "-q:v", "2", str(self.dir / "h.jpg"))
        for name, ctype, crop, red in (("h.png", "image/png", "0,0,400,150", True),
                                       ("h.jpg", "image/jpeg", "400,450,400,150", False)):
            with self.subTest(name=name):
                st, j = self.upload_crop(name, ctype, crop)
                self.assertEqual(st, 201, j)
                row = self.approve(j["id"])
                self.assertEqual(row["status"], "approved", row)
                it = next(i for i in self.catalog()["items"] if i["id"] == row["item"])
                f = self.app.public / it["file"]
                self.assertEqual(probe(f)["streams"][0]["width"], 1920)
                r, _, b = mean_rgb(f)
                self.assertGreater(r if red else b, 200)
                self.assertLess(b if red else r, 60)
        # a turned video: the frame is in the displayed (turned) picture, where the halves are top and bottom
        halves("400x300", "-r", "10", "-c:v", "libx264", "-pix_fmt", "yuv420p", str(self.dir / "hv.mp4"))
        ff("-display_rotation", "90", "-i", str(self.dir / "hv.mp4"), "-c", "copy", str(self.dir / "hvt.mp4"))
        top, bottom = (mean_rgb(self.dir / "hvt.mp4", f"crop=300:112:0:{y}") for y in (0, 288))
        self.assertGreater(max(abs(a - b) for a, b in zip(top, bottom, strict=True)), 150)
        st, j = self.upload_crop("hvt.mp4", "video/mp4", "0,288,300,112")
        self.assertEqual(st, 201, j)
        row = self.approve(j["id"])
        self.assertEqual(row["status"], "approved", row)
        it = next(i for i in self.catalog()["items"] if i["id"] == row["item"])
        got = mean_rgb(self.app.public / it["file"])
        self.assertLess(max(abs(a - b) for a, b in zip(got, bottom, strict=True)), 40, (got, bottom))

    def test_admin_upload_takes_a_crop_frame(self):
        halves("800x600", "-frames:v", "1", str(self.dir / "ha.png"))
        q = api.urllib.parse.urlencode({"title": "С рамкой", "crop": "400,0,400,150"})
        st, j = self.req(self.adm, "POST", f"/api/admin/uploads?{q}", (self.dir / "ha.png").read_bytes(),
                         {"Content-Type": "image/png", "Origin": ORIGIN})
        self.assertEqual(st, 202, j)
        row = self.wait_status(j["id"])
        self.assertEqual((row["status"], row["crop"]), ("approved", [400, 0, 400, 150]))
        it = next(i for i in self.catalog()["items"] if i["id"] == row["item"])
        r, _, b = mean_rgb(self.app.public / it["file"])
        self.assertGreater(b, 200)
        self.assertLess(r, 60)

    def test_old_database_gets_the_crop_column(self):
        db = self.dir / "old.sqlite"
        con = sqlite3.connect(db)
        con.executescript(api.SCHEMA.replace("    crop TEXT NOT NULL DEFAULT '',\n", ""))
        con.close()
        for _ in range(2):  # opening it again changes nothing
            store = api.Store(db)
            self.assertIn("crop", [r["name"] for r in store.all("PRAGMA table_info(uploads)")])
            store.db.close()

    def test_failed_transcode(self):
        _, j = self.upload("a.png", "image/png")
        self.app.cfg.ffmpeg = "false"
        row = self.approve(j["id"])
        self.assertEqual(row["status"], "failed")
        self.assertFalse(any(self.app.incoming.iterdir()))
        self.assertEqual(list(self.app.files.iterdir()), [])
        self.assertEqual(self.admin("POST", f"/api/admin/uploads/{j['id']}/reject", {"reason": ""})[0], 200)

    def test_stop_during_processing_keeps_the_upload(self):
        _, j = self.upload("a.png", "image/png")
        src = self.app.incoming / f"{j['id']}.png"
        started = self.dir / "ffmpeg-started"
        slow = self.dir / "slow-ffmpeg"
        slow.write_text(f"#!/bin/sh\ntouch {started}\nexec sleep 60\n")
        slow.chmod(0o755)
        real, self.app.cfg.ffmpeg = self.app.cfg.ffmpeg, str(slow)
        st, _ = self.admin("POST", f"/api/admin/uploads/{j['id']}/approve", {"title": "Одобрено", "tags": []})
        self.assertEqual(st, 202)
        end = time.time() + 30
        while not started.exists() and time.time() < end:
            time.sleep(0.05)
        self.assertTrue(started.exists())
        t0 = time.monotonic()
        self.app.stop()
        self.assertLess(time.monotonic() - t0, 4)  # ffmpeg was ended, not waited for
        row = self.app.store.one("SELECT status, error FROM uploads WHERE id = ?", (j["id"],))
        self.assertEqual((row["status"], row["error"]), ("processing", ""))
        self.assertTrue(src.is_file())
        self.assertEqual(list(self.app.files.iterdir()) + list(self.app.posters.iterdir()), [])
        # the next start processes it
        self.cfg.ffmpeg = real
        again = api.App(self.cfg)
        again.start()
        try:
            end = time.time() + 60
            while time.time() < end:
                row = again.store.one("SELECT status, item FROM uploads WHERE id = ?", (j["id"],))
                if row["status"] != "processing":
                    break
                time.sleep(0.1)
            self.assertEqual(row["status"], "approved")
            self.assertTrue((again.files / f"{row['item']}.png").is_file())
            self.assertFalse(src.exists())
        finally:
            again.stop()

    def test_catalog_rebuild_failure_keeps_the_item(self):
        _, j = self.upload("a.png", "image/png")
        real, calls = self.app.build_catalog, []

        def flaky():
            calls.append(1)
            if len(calls) == 1:
                raise OSError("disk full")
            return real()

        self.app.build_catalog = flaky
        row = self.approve(j["id"])
        self.assertEqual(row["status"], "approved", row)
        it = self.app.store.one("SELECT * FROM items WHERE id = ?", (row["item"],))
        self.assertIsNotNone(it)
        self.assertTrue((self.app.files / f"{row['item']}.png").is_file())
        self.assertTrue((self.app.posters / f"{row['item']}.jpg").is_file())
        # approve() waited for the item in catalog.json: the retry came from the rebuild loop
        self.assertIn(row["item"], [i["id"] for i in self.catalog()["items"]])

    def test_reject_failed_drops_its_item_row(self):
        _, j = self.upload("a.png", "image/png")
        self.app.cfg.ffmpeg = "false"
        self.assertEqual(self.approve(j["id"])["status"], "failed")
        # what an earlier failure after the item was written could leave behind
        self.app.store.run("INSERT INTO items (id, upload, type, title, description, tags, ext, width, height, "
                           "duration, size, sha256, added) VALUES ('u-0000beef', ?, 'image', 't', '', '[]', 'png', "
                           "1920, 720, NULL, 1, 'x', '2026-01-01T00:00:00Z')", (j["id"],))
        (self.app.files / "u-0000beef.png").write_bytes(b"x")
        (self.app.posters / "u-0000beef.jpg").write_bytes(b"x")
        self.app.build_catalog()
        self.assertIn("u-0000beef", [i["id"] for i in self.catalog()["items"]])
        self.assertEqual(self.admin("POST", f"/api/admin/uploads/{j['id']}/reject", {})[0], 200)
        self.assertEqual(self.app.store.all("SELECT * FROM items WHERE upload IS NOT NULL"), [])
        self.assertEqual(list(self.app.files.iterdir()) + list(self.app.posters.iterdir()), [])
        self.assertNotIn("u-0000beef", [i["id"] for i in self.catalog()["items"]])

    def test_tx_releases_the_lock_on_errors(self):
        store, real = self.app.store, self.app.store.db

        class Flaky:
            def __init__(self, fail):
                self.fail, self.sql = fail, []

            @property
            def in_transaction(self):
                return real.in_transaction

            def execute(self, sql, *args):
                self.sql.append(sql)
                if sql == self.fail:
                    raise sqlite3.OperationalError("database is locked")
                return real.execute(sql, *args)

        def lock_is_free():  # from another thread: the RLock lets its owner in anyway
            got = []

            def take():
                got.append(store.lock.acquire(timeout=1))
                if got[0]:
                    store.lock.release()

            t = threading.Thread(target=take)
            t.start()
            t.join()
            return got[0]

        try:
            for fail, expected in (("BEGIN IMMEDIATE", ["BEGIN IMMEDIATE"]),
                                   ("COMMIT", ["BEGIN IMMEDIATE", "SELECT 1", "COMMIT", "ROLLBACK"])):
                store.db = Flaky(fail)
                with self.assertRaises(sqlite3.OperationalError), store.tx() as db:
                    db.execute("SELECT 1")
                self.assertEqual(store.db.sql, expected)
                self.assertFalse(real.in_transaction)
                self.assertTrue(lock_is_free(), fail)
        finally:
            store.db = real
        self.assertEqual(self.upload("a.png", "image/png")[0], 201)

    def test_reject(self):
        _, j = self.upload("a.png", "image/png")
        st, r = self.admin("POST", f"/api/admin/uploads/{j['id']}/reject", {"reason": "Не по теме"})
        self.assertEqual((st, r["status"]), (200, "rejected"))
        self.assertEqual(list(self.app.incoming.iterdir()), [])
        _, mine = self.req(self.pub, "GET", f"/api/uploads?client={self.client}")
        self.assertEqual((mine["uploads"][0]["status"], mine["uploads"][0]["reason"]), ("rejected", "Не по теме"))
        self.assertEqual(self.admin("POST", f"/api/admin/uploads/{j['id']}/reject", {})[0], 409)
        self.assertEqual(self.admin("POST", "/api/admin/uploads/up-0000000000000000/reject", {})[0], 404)

    def test_edit_and_delete_item(self):
        _, j = self.upload("a.png", "image/png")
        item_id = self.approve(j["id"])["item"]
        st, it = self.admin("PATCH", f"/api/admin/items/{item_id}", {"title": "Новое", "tags": ["winter"]})
        self.assertEqual((st, it["title"], it["tags"], it["description"]), (200, "Новое", ["winter"], "Описание"))
        self.assertEqual(self.admin("PATCH", f"/api/admin/items/{item_id}", {"tags": ["bogus"]})[0], 400)
        self.assertEqual(self.admin("PATCH", "/api/admin/items/u-00000000", {"title": "x"})[0], 404)
        self.assertEqual(next(i for i in self.catalog()["items"] if i["id"] == item_id)["title"], "Новое")
        self.assertEqual(self.req(self.pub, "POST", "/api/downloads", {"id": item_id, "client": self.client})[0], 204)
        _, items = self.admin("GET", "/api/admin/items")
        self.assertEqual({i["id"]: i["downloads"] for i in items["items"]},
                         {item_id: 1, "winter-old": 0, "winter-new": 0})
        self.assertEqual(self.admin("DELETE", f"/api/admin/items/{item_id}")[0], 204)
        self.assertNotIn(item_id, [i["id"] for i in self.catalog()["items"]])
        self.assertEqual(list(self.app.files.iterdir()) + list(self.app.posters.iterdir()), [])
        self.assertEqual(self.app.store.all("SELECT * FROM downloads"), [])
        self.assertEqual(self.admin("DELETE", "/api/admin/items/winter-new")[0], 204)  # a wallpaper with no upload
        self.assertEqual([i["id"] for i in self.catalog()["items"]], ["winter-old"])
        _, mine = self.req(self.pub, "GET", f"/api/uploads?client={self.client}")
        self.assertEqual(mine["uploads"][0]["status"], "rejected")
        self.assertEqual(self.req(self.pub, "POST", "/api/downloads", {"id": item_id, "client": self.client})[0], 404)
        self.assertEqual(self.upload("a.png", "image/png")[0], 201)

    # ---------- downloads and catalog ----------

    def test_downloads_counted_once_per_client(self):
        other = str(uuid.uuid4())
        for client in (self.client, self.client, self.client.upper(), other):
            st, _ = self.req(self.pub, "POST", "/api/downloads", {"id": "winter-old", "client": client})
            self.assertEqual(st, 204)
        # sendBeacon sends text/plain
        st, _ = self.req(self.pub, "POST", "/api/downloads", json.dumps({"id": "winter-new", "client": other}).encode(),
                         {"Content-Type": "text/plain;charset=UTF-8"})
        self.assertEqual(st, 204)
        self.assertEqual(self.req(self.pub, "POST", "/api/downloads", {"id": "nope", "client": other})[0], 404)
        self.assertEqual(self.req(self.pub, "POST", "/api/downloads", {"id": "../x", "client": other})[0], 400)
        self.assertEqual(self.req(self.pub, "POST", "/api/downloads", {"id": "winter-old", "client": "x"})[0], 400)
        self.assertEqual(self.req(self.pub, "POST", "/api/downloads", b"{bad")[0], 400)
        self.assertEqual(self.req(self.pub, "POST", "/api/downloads", b"x" * 2000)[0], 413)
        end = time.time() + 5
        while time.time() < end:
            counts = {i["id"]: i["downloads"] for i in self.catalog()["items"]}
            if counts == {"winter-old": 2, "winter-new": 1}:
                break
            time.sleep(0.1)
        self.assertEqual(counts, {"winter-old": 2, "winter-new": 1})

    def test_download_rebuild_is_debounced(self):
        self.app.cfg.rebuild_interval = 3600
        self.app.build_catalog()
        before = self.catalog()["updated"]
        self.req(self.pub, "POST", "/api/downloads", {"id": "winter-old", "client": self.client})
        time.sleep(0.5)
        self.assertEqual({i["id"]: i["downloads"] for i in self.catalog()["items"]}["winter-old"], 0)
        self.app.request_rebuild(now=True)  # what SIGHUP does
        time.sleep(0.5)
        self.assertEqual({i["id"]: i["downloads"] for i in self.catalog()["items"]}["winter-old"], 1)
        self.assertGreaterEqual(self.catalog()["updated"], before)

    def test_catalog_order_tags_and_no_source(self):
        _, j = self.upload("a.png", "image/png")
        item_id = self.approve(j["id"])["item"]
        # a tag that is not in the dictionary stays out of catalog.json
        self.app.store.run("UPDATE items SET tags = ? WHERE id = 'winter-old'", ('["gone", "winter"]',))
        cat = self.app.build_catalog()
        self.assertEqual(cat, self.catalog())
        self.assertEqual([i["id"] for i in cat["items"]], [item_id, "winter-new", "winter-old"])
        self.assertEqual(cat["items"][2]["tags"], ["winter"])
        self.assertFalse(any("source" in i for i in cat["items"]))
        self.assertEqual((cat["items"][2]["file"], cat["items"][2]["poster"]),
                         ("files/winter-old.jpg", "posters/winter-old.jpg"))
        self.assertEqual(cat["tagGroups"], [{"id": "season", "title": "Сезон"}, {"id": "time", "title": "Время"}])
        self.assertEqual(cat["tags"], [{"id": "winter", "title": "Зима", "group": "season"},
                                       {"id": "night", "title": "Ночь", "group": "time"}])

    def test_tags_admin(self):
        st, g = self.admin("POST", "/api/admin/tag-groups", {"title": "Место"})
        self.assertEqual((st, g), (201, {"id": "mesto", "title": "Место"}))
        self.assertEqual(self.admin("POST", "/api/admin/tag-groups", {"title": "Место"})[1]["id"], "mesto-2")
        self.assertEqual(self.admin("DELETE", "/api/admin/tag-groups/mesto-2")[0], 204)
        st, t = self.admin("POST", "/api/admin/tags", {"title": "Железная дорога", "group": "mesto"})
        self.assertEqual((st, t), (201, {"id": "zheleznaya-doroga", "title": "Железная дорога", "group": "mesto"}))
        st, t = self.admin("POST", "/api/admin/tags", {"title": "Снег", "group": "season", "position": 0})
        self.assertEqual((st, t["id"]), (201, "sneg"))
        self.assertEqual(self.admin("POST", "/api/admin/tags", {"title": "x", "group": "nope"})[0], 400)
        self.assertEqual(self.admin("POST", "/api/admin/tags", {"title": " ", "group": "season"})[0], 400)
        self.assertEqual(self.admin("POST", "/api/admin/tags", {"title": "x", "group": "season", "position": -1})[0],
                         400)
        self.assertEqual(self.admin("POST", "/api/admin/tags", {"title": "x", "group": "season"}, origin=None)[0], 403)
        tags = lambda: [(t["id"], t["group"]) for t in self.catalog()["tags"]]
        self.assertEqual(tags(), [("sneg", "season"), ("winter", "season"), ("night", "time"),
                                  ("zheleznaya-doroga", "mesto")])
        # renaming keeps the id; moving to another group puts the tag at the given place there
        st, t = self.admin("PATCH", "/api/admin/tags/winter", {"title": "Зима снежная", "group": "time", "position": 1})
        self.assertEqual((st, t), (200, {"id": "winter", "title": "Зима снежная", "group": "time"}))
        self.assertEqual(tags(), [("sneg", "season"), ("night", "time"), ("winter", "time"),
                                  ("zheleznaya-doroga", "mesto")])
        self.assertEqual(self.admin("PATCH", "/api/admin/tags/winter", {"position": 0})[0], 200)
        self.assertEqual(self.admin("PATCH", "/api/admin/tag-groups/mesto", {"position": 0, "title": "Места"})[0], 200)
        self.assertEqual(self.catalog()["tagGroups"][0], {"id": "mesto", "title": "Места"})
        self.assertEqual(tags(), [("zheleznaya-doroga", "mesto"), ("sneg", "season"), ("winter", "time"),
                                  ("night", "time")])
        self.assertEqual(self.admin("PATCH", "/api/admin/tags/winter", {})[0], 400)
        self.assertEqual(self.admin("PATCH", "/api/admin/tags/nope", {"title": "x"})[0], 404)
        # a group with tags stays; deleting a tag takes it off the wallpapers and the pending uploads
        st, j = self.admin("DELETE", "/api/admin/tag-groups/time")
        self.assertEqual((st, j["error"]), (409, "conflict"))
        self.upload("a.png", "image/png", tags="winter")
        _, items = self.admin("GET", "/api/admin/items")
        self.assertEqual({t["id"]: t["items"] for t in items["tags"]},
                         {"zheleznaya-doroga": 0, "sneg": 0, "winter": 1, "night": 1})
        self.assertEqual(self.admin("DELETE", "/api/admin/tags/winter"), (200, {"id": "winter", "items": 1}))
        self.assertEqual(next(i for i in self.catalog()["items"] if i["id"] == "winter-old")["tags"], [])
        self.assertEqual(self.app.store.one("SELECT tags FROM items WHERE id = 'winter-old'")["tags"], "[]")
        _, adm = self.admin("GET", "/api/admin/uploads?status=pending")
        self.assertEqual(adm["uploads"][0]["tags"], [])
        self.assertEqual(self.admin("DELETE", "/api/admin/tags/night")[0], 200)
        self.assertEqual(self.admin("DELETE", "/api/admin/tag-groups/time")[0], 204)
        self.assertEqual([g["id"] for g in self.catalog()["tagGroups"]], ["mesto", "season"])
        self.assertEqual(self.app.store.all("SELECT id, pos FROM tag_groups ORDER BY pos"),
                         [{"id": "mesto", "pos": 0}, {"id": "season", "pos": 1}])

    # ---------- files kept as they are ----------

    def test_clean_png_and_jpeg(self):
        plain = png_bytes()
        self.assertEqual(api.clean_png(plain), plain)
        self.assertEqual(api.clean_png(png_bytes(extra=[(b"tEXt", b"Author\0secret"), (b"tIME", b"\x07\xea\1\1\0\0\0")])),
                         plain)
        self.assertEqual(api.clean_png(plain + b"trailing junk"), plain)
        self.assertIsNone(api.clean_png(png_bytes(extra=[(b"tRNS", b"\0\0\0\0\0\0")])))  # transparency
        self.assertIsNone(api.clean_png(png_bytes(w=1920, h=721)))
        self.assertIsNone(api.clean_png(png_bytes(colour=6)))  # RGBA
        broken = bytearray(plain)
        broken[50] ^= 1  # inside IDAT: its CRC no longer matches
        self.assertIsNone(api.clean_png(bytes(broken)))
        jpg = self.dir / "j.jpg"
        ff("-f", "lavfi", "-i", "testsrc2=size=1920x720", "-frames:v", "1", "-flags:v", "+bitexact", str(jpg))
        base = jpg.read_bytes()
        self.assertEqual(api.clean_jpeg(base), base)
        self.assertEqual(api.clean_jpeg(with_jpeg_segments(base, exif(1)) + b"tail"), base)
        self.assertIsNone(api.clean_jpeg(with_jpeg_segments(base, exif(6))))  # rotated by EXIF
        self.assertEqual(api.clean_jpeg(base + base), base)  # a decoder shows the first picture only
        ff("-f", "lavfi", "-i", "testsrc2=size=1280x720", "-frames:v", "1", str(self.dir / "s.jpg"))
        self.assertIsNone(api.clean_jpeg((self.dir / "s.jpg").read_bytes()))

    def test_fitting_png_is_kept(self):
        dirty = png_bytes(extra=[(b"tEXt", b"Author\0secret")], seed=1)
        (self.dir / "dirty.png").write_bytes(dirty)
        _, j = self.upload("dirty.png", "image/png", data=dirty)
        row = self.approve(j["id"])
        self.assertEqual(row["status"], "approved", row)
        it = next(i for i in self.catalog()["items"] if i["id"] == row["item"])
        out = (self.app.public / it["file"]).read_bytes()
        self.assertEqual(out, png_bytes(seed=1))  # the same chunks minus tEXt: pixels were not recoded
        self.assertNotEqual(it["sha256"], hashlib.sha256(dirty).hexdigest())
        self.assertEqual(it["sha256"], hashlib.sha256(out).hexdigest())
        self.assertEqual(frames(self.app.public / it["file"]), frames(self.dir / "dirty.png"))

    def test_fitting_jpeg_is_kept_and_others_recoded(self):
        src = self.dir / "k.jpg"
        ff("-f", "lavfi", "-i", "testsrc2=size=1920x720", "-frames:v", "1", "-q:v", "9", "-flags:v", "+bitexact",
           str(src))
        base = src.read_bytes()
        dirty = with_jpeg_segments(base, exif(1), b"\xff\xfe\x00\x08secret")
        rotated = with_jpeg_segments(base, exif(6))
        for data, kept in ((dirty, True), (rotated, False)):
            with self.subTest(kept=kept):
                _, j = self.upload("k.jpg", "image/jpeg", data=data, client=str(uuid.uuid4()))
                row = self.approve(j["id"])
                self.assertEqual(row["status"], "approved", row)
                out = (self.app.files / f"{row['item']}.jpg").read_bytes()
                self.assertNotIn(b"secret", out)
                self.assertEqual(out == base, kept)

    def test_fitting_video_is_remuxed(self):
        src = self.dir / "fit.mp4"
        ff("-f", "lavfi", "-i", "testsrc2=size=1920x720:rate=10", "-f", "lavfi", "-i", "sine=frequency=440",
           "-t", "1", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "35", "-pix_fmt", "yuv420p", "-c:a", "aac",
           "-shortest", "-metadata", "title=secret", str(src))
        _, j = self.upload("fit.mp4", "video/mp4", data=src.read_bytes())
        row = self.approve(j["id"])
        self.assertEqual(row["status"], "approved", row)
        out = self.app.files / f"{row['item']}.mp4"
        p = probe(out)
        self.assertEqual([(s["codec_type"], s["codec_name"]) for s in p["streams"]], [("video", "h264")])
        self.assertNotIn(b"secret", out.read_bytes())
        self.assertEqual(packets(out), packets(src))  # the coded frames are the source's, byte for byte
        self.assertEqual(frames(out), frames(src))

    def test_unfitting_video_is_recoded(self):
        src = self.dir / "444.mp4"
        ff("-f", "lavfi", "-i", "testsrc2=size=1920x720:rate=10", "-t", "0.5", "-c:v", "libx264", "-preset",
           "ultrafast", "-crf", "35", "-pix_fmt", "yuv444p", str(src))
        _, j = self.upload("444.mp4", "video/mp4", data=src.read_bytes())
        row = self.approve(j["id"])
        self.assertEqual(row["status"], "approved", row)
        out = self.app.files / f"{row['item']}.mp4"
        s = subprocess.run(["ffprobe", "-v", "error", "-show_entries", "stream=pix_fmt", "-of", "csv=p=0", str(out)],
                           check=True, capture_output=True, text=True).stdout.strip()
        self.assertEqual(s, "yuv420p")
        self.assertNotEqual(packets(out), packets(src))

    def test_broken_fitting_video_fails(self):
        src = self.dir / "broken.mp4"
        ff("-f", "lavfi", "-i", "testsrc2=size=1920x720:rate=10", "-t", "2", "-c:v", "libx264", "-preset",
           "ultrafast", "-crf", "35", "-pix_fmt", "yuv420p", "-movflags", "+faststart", str(src))
        data = bytearray(src.read_bytes())
        mdat = data.index(b"mdat")
        at = mdat + (len(data) - mdat) // 2
        data[at:at + 4096] = bytes(range(256)) * 16  # the container stays readable, slices do not
        _, j = self.upload("broken.mp4", "video/mp4", data=bytes(data))
        row = self.approve(j["id"])
        self.assertEqual(row["status"], "failed", row)
        self.assertTrue(row["error"].startswith("decode:"), row["error"])
        self.assertEqual(list(self.app.files.iterdir()), [])

    # ---------- uploads from the moderation page ----------

    def admin_upload(self, data, ctype, origin=ORIGIN, **query):
        q = api.urllib.parse.urlencode({"title": "С модерации", **query})
        headers = {"Content-Type": ctype, **({"Origin": origin} if origin else {})}
        return self.req(self.adm, "POST", f"/api/admin/uploads?{q}", data, headers)

    def test_admin_upload_goes_straight_to_the_catalog(self):
        self.app.cfg.per_client = 0  # moderation uploads are not counted against the public queue
        data = png_bytes(seed=2)
        self.assertEqual(self.admin_upload(data, "image/png", origin=None)[0], 403)
        self.assertEqual(self.admin_upload(data, "image/png", tags="bogus")[0], 400)
        self.assertEqual(self.admin_upload(data, "text/plain")[0], 415)
        self.assertEqual(self.admin_upload(b"\0" * (api.MiB + 1), "image/png")[0], 413)
        st, j = self.admin_upload(data, "image/png", tags="winter,night", description="Пиксели", name="/x/p.png")
        self.assertEqual((st, j["status"]), (202, "processing"), j)
        row = self.wait_status(j["id"])
        self.assertEqual(row["status"], "approved", row)
        it = next(i for i in self.catalog()["items"] if i["id"] == row["item"])
        self.assertEqual((it["title"], it["description"], it["tags"]), ("С модерации", "Пиксели", ["winter", "night"]))
        self.assertEqual((self.app.public / it["file"]).read_bytes(), data)
        self.assertEqual((row["client"], row["ip"], row["name"]), ("", "", "p.png"))
        self.assertEqual(self.admin_upload(data, "image/png")[0], 409)
        self.assertEqual(self.req(self.pub, "POST", "/api/admin/uploads", data, {"Content-Type": "image/png"})[0], 404)


if __name__ == "__main__":
    unittest.main()
