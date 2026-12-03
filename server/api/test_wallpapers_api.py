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
import zlib
import unittest
import uuid

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import wallpapers_api as api  # noqa: E402

ORIGIN = "http://admin.test:8080"


def ff(*args):
    subprocess.run(["ffmpeg", "-v", "error", "-y", *args], check=True)


def probe(path):
    out = subprocess.run(["ffprobe", "-v", "error", "-show_entries",
                          "stream=codec_type,codec_name,width,height:format_tags", "-of", "json", str(path)],
                         check=True, capture_output=True, text=True).stdout
    return json.loads(out)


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
        official = self.dir / "official.json"
        self.official_sha = hashlib.sha256((self.media / "b.jpg").read_bytes()).hexdigest()
        official.write_text(json.dumps({
            "format": 3,
            "tagGroups": [{"id": "season", "title": "Сезон"}, {"id": "time", "title": "Время"}],
            "tags": [{"id": "winter", "title": "Зима", "group": "season"},
                     {"id": "night", "title": "Ночь", "group": "time"}],
            "items": [
                {"id": "winter-old", "type": "image", "title": "Старая", "description": "", "tags": ["winter"],
                 "file": "official/files/winter-old.jpg", "poster": "official/posters/winter-old.jpg",
                 "width": 1920, "height": 720, "size": 10, "sha256": self.official_sha,
                 "added": "2026-01-01T00:00:00Z"},
                {"id": "winter-new", "type": "video", "title": "Новая", "description": "", "tags": ["night"],
                 "file": "official/files/winter-new.mp4", "poster": "official/posters/winter-new.jpg",
                 "width": 1920, "height": 720, "duration": 20.0, "size": 10, "sha256": "0" * 64,
                 "added": "2026-02-01T00:00:00Z"},
            ]}))
        self.cfg = api.Config(data=self.dir / "data", official=official, public_addr=("127.0.0.1", 0),
                              admin_addr=("127.0.0.1", 0), admin_origins=(ORIGIN,), max_video=2 * api.MiB,
                              max_image=1 * api.MiB, max_duration=2.5, per_client=2, queue_items=4,
                              queue_bytes=20 * api.MiB, min_free=0, rebuild_interval=0.3, read_timeout=5,
                              per_ip=100)
        self.app = api.App(self.cfg)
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
        end = time.time() + timeout
        while time.time() < end:
            _, j = self.admin("GET", "/api/admin/uploads")
            row = next(u for u in j["uploads"] if u["id"] == upload_id)
            if row["status"] in statuses:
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
        self.assertEqual(headers_only("video/mp4", 50 * api.MiB + 1), 413)
        self.assertEqual(headers_only("video/mp4", 50 * api.MiB), 400)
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
        for seconds, want in ((59, 201), (61, 413)):
            path = self.dir / f"d{seconds}.mp4"
            ff("-f", "lavfi", "-i", "testsrc2=size=320x240:rate=1", "-t", str(seconds), "-c:v", "libx264",
               "-pix_fmt", "yuv420p", "-preset", "ultrafast", str(path))
            st, j = self.upload(path.name, "video/mp4", data=path.read_bytes())
            self.assertEqual(st, want, (seconds, j))

    def test_duplicates(self):
        st, j = self.upload("a.png", "image/png")
        self.assertEqual(st, 201)
        self.assertEqual(self.upload("a.png", "image/png", client=str(uuid.uuid4()))[0], 409)
        self.assertEqual(self.upload("b.jpg", "image/jpeg")[0], 409)  # same sha256 as an official item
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
        up = lambda i, ip: self.upload(f"p{i}.png", "image/png", client=str(uuid.uuid4()), ip=ip)  # noqa: E731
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
        vp8l = lambda w, h: b"\x2f" + struct.pack("<I", (w - 1) | (h - 1) << 14) + b"\0" * 20  # noqa: E731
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
        sizes = {n: api.image_sizes(self.media / n, d) for n, d in
                 (("a.png", "png_pipe"), ("b.jpg", "jpeg_pipe"), ("c.webp", "webp_pipe"))}
        self.assertEqual(sizes, {"a.png": [(400, 300)], "b.jpg": [(640, 480)], "c.webp": [(500, 250)]})
        ff("-f", "lavfi", "-i", "testsrc=size=333x111", "-frames:v", "1", "-c:v", "libwebp", "-lossless", "1",
           str(self.dir / "l.webp"))
        self.assertEqual(api.image_sizes(self.dir / "l.webp", "webp_pipe"), [(333, 111)])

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
        self.assertRegex(item_id, r"^u-[0-9a-f]{8}$")
        self.assertFalse(src.exists())
        cat = self.catalog()
        self.assertEqual(cat["format"], 3)
        it = next(i for i in cat["items"] if i["id"] == item_id)
        self.assertEqual((it["type"], it["source"], it["title"], it["tags"]), ("video", "user", "Ночной тест", ["night"]))
        self.assertEqual((it["file"], it["poster"]), (f"users/files/{item_id}.mp4", f"users/posters/{item_id}.jpg"))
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

    def test_failed_transcode(self):
        _, j = self.upload("a.png", "image/png")
        self.app.cfg.ffmpeg = "false"
        row = self.approve(j["id"])
        self.assertEqual(row["status"], "failed")
        self.assertFalse(any(self.app.incoming.iterdir()))
        self.assertEqual(list(self.app.files.iterdir()), [])
        self.assertEqual(self.admin("POST", f"/api/admin/uploads/{j['id']}/reject", {"reason": ""})[0], 200)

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
        end = time.time() + 5  # the retry comes from the rebuild loop
        while time.time() < end and row["item"] not in [i["id"] for i in self.catalog()["items"]]:
            time.sleep(0.1)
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
        self.assertEqual(self.app.store.all("SELECT * FROM items"), [])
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
                with self.assertRaises(sqlite3.OperationalError):
                    with store.tx() as db:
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
        self.assertEqual([(i["id"], i["downloads"]) for i in items["items"]], [(item_id, 1)])
        self.assertEqual(self.admin("DELETE", f"/api/admin/items/{item_id}")[0], 204)
        self.assertNotIn(item_id, [i["id"] for i in self.catalog()["items"]])
        self.assertEqual(list(self.app.files.iterdir()) + list(self.app.posters.iterdir()), [])
        self.assertEqual(self.app.store.all("SELECT * FROM downloads"), [])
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

    def test_catalog_order_and_official_reload(self):
        _, j = self.upload("a.png", "image/png")
        item_id = self.approve(j["id"])["item"]
        cat = self.catalog()
        self.assertEqual([i["id"] for i in cat["items"]], [item_id, "winter-new", "winter-old"])
        self.assertEqual([i["source"] for i in cat["items"]], ["user", "official", "official"])
        self.assertEqual([t["id"] for t in cat["tags"]], ["winter", "night"])
        off = json.loads(self.cfg.official.read_text())
        off["items"] = off["items"][:1]
        off["tags"] = off["tags"][:1]
        self.cfg.official.write_text(json.dumps(off))
        self.app.build_catalog()
        cat = self.catalog()
        self.assertEqual([i["id"] for i in cat["items"]], [item_id, "winter-old"])
        self.assertEqual(cat["items"][0]["tags"], [])  # "night" is gone from the tag list
        self.assertEqual(self.req(self.pub, "POST", "/api/downloads", {"id": "winter-new", "client": self.client})[0],
                         404)


if __name__ == "__main__":
    unittest.main()
