#!/usr/bin/env python3
"""Serves test/fixtures over http with a speed limit, so that download and upload progress is visible on the emulator,
and answers the public API of docs/API.md the simple way:

    python3 test/serve.py [port] [KB/s]      defaults 8765, 400

- POST /api/downloads    {"id", "client"}: 204 for an id of the catalog, 404 otherwise, 400 for a bad client.
- POST /api/uploads      the body is saved to a temporary folder (printed at start), 201 {"id", "status": "pending"};
                         the checks of API.md on client, title, Content-Type, Content-Length, size and a repeated
                         file (409).
- GET  /api/uploads?client=   the uploads of the client, newest first, from <folder>/uploads.json: edit "status" and
                         "reason" there to see the other statuses in the app.

In the emulator the catalog is then http://10.0.2.2:<port>/catalog.json (or localhost after adb reverse).
"""
import functools
import hashlib
import http.server
import json
import os
import re
import sys
import tempfile
import threading
import time
import uuid
from datetime import datetime, timezone
from urllib.parse import parse_qs, urlsplit

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8765
RATE = int(sys.argv[2]) * 1024 if len(sys.argv) > 2 else 400 * 1024
ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixtures")
INBOX = tempfile.mkdtemp(prefix="wallpapers-uploads-")
STATE = os.path.join(INBOX, "uploads.json")
LOCK = threading.Lock()
CLIENT = re.compile(r"^[0-9a-f-]{36}$")
MB = 1024 * 1024
LIMITS = {"video/mp4": 200 * MB, "video/quicktime": 200 * MB, "image/jpeg": 30 * MB, "image/png": 30 * MB,
          "image/webp": 30 * MB}
EXT = {"video/mp4": ".mp4", "video/quicktime": ".mov", "image/jpeg": ".jpg", "image/png": ".png", "image/webp": ".webp"}
downloads = set()


def catalog_ids():
    with open(os.path.join(ROOT, "catalog.json"), encoding="utf-8") as f:
        return {it["id"] for it in json.load(f)["items"]}


def load_uploads():
    try:
        with open(STATE, encoding="utf-8") as f:
            return json.load(f)
    except FileNotFoundError:
        return []


class Handler(http.server.SimpleHTTPRequestHandler):
    # Keep-alive as behind nginx: the app reuses connections, an HTTP/1.0 close under a pooled one breaks a POST.
    protocol_version = "HTTP/1.1"

    def copyfile(self, source, outputfile):
        chunk = max(1024, RATE // 20)
        while True:
            buf = source.read(chunk)
            if not buf:
                break
            outputfile.write(buf)
            time.sleep(len(buf) / RATE)

    def answer(self, code, body=None):
        data = b"" if body is None else json.dumps(body, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        if body is not None:
            self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def error(self, code, kind, message):
        # The body of a refused upload is not read: the connection cannot carry another request.
        self.close_connection = True
        self.answer(code, {"error": kind, "message": message})

    def do_GET(self):
        url = urlsplit(self.path)
        if url.path != "/api/uploads":
            return super().do_GET()
        client = parse_qs(url.query).get("client", [""])[0]
        if not CLIENT.match(client):
            return self.error(400, "bad-client", "Неверный client")
        with LOCK:
            mine = [{k: v for k, v in u.items() if k not in ("client", "file", "size", "tags", "name", "sha256")}
                    for u in load_uploads() if u["client"] == client]
        self.answer(200, {"uploads": list(reversed(mine))})

    def do_POST(self):
        url = urlsplit(self.path)
        if url.path == "/api/downloads":
            return self.post_download()
        if url.path == "/api/uploads":
            return self.post_upload(parse_qs(url.query))
        self.error(404, "not-found", "Нет такого адреса")

    def post_download(self):
        try:
            body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", "0"))) or b"{}")
        except ValueError:
            return self.error(400, "bad-json", "Тело не JSON")
        if not CLIENT.match(str(body.get("client", ""))):
            return self.error(400, "bad-client", "Неверный client")
        if body.get("id") not in catalog_ids():
            return self.error(404, "not-found", "Нет такой заставки")
        key = (body["id"], body["client"])
        print(("repeat " if key in downloads else "") + "download", *key, flush=True)
        downloads.add(key)
        self.answer(204)

    def post_upload(self, query):
        client = query.get("client", [""])[0]
        title = query.get("title", [""])[0].strip()
        tags = [t for t in query.get("tags", [""])[0].split(",") if t]
        mime = self.headers.get("Content-Type", "").split(";")[0].strip()
        if not CLIENT.match(client):
            return self.error(400, "bad-client", "Неверный client")
        if not 1 <= len(title) <= 60:
            return self.error(400, "bad-title", "Название — от 1 до 60 символов")
        if self.headers.get("Content-Length") is None:
            return self.error(411, "no-length", "Нужен Content-Length")
        if mime not in LIMITS:
            return self.error(415, "bad-type", "Это не видео mp4/mov и не картинка jpeg/png/webp")
        size = int(self.headers["Content-Length"])
        if size > LIMITS[mime]:
            return self.error(413, "too-big", f"Файл больше {LIMITS[mime] // MB} МБ")
        upload = "up-" + uuid.uuid4().hex[:12]
        path = os.path.join(INBOX, upload + EXT[mime])
        left = size
        digest = hashlib.sha256()
        with open(path, "wb") as f:
            while left > 0:
                buf = self.rfile.read(min(left, max(1024, RATE // 20)))
                if not buf:
                    break
                f.write(buf)
                digest.update(buf)
                left -= len(buf)
                time.sleep(len(buf) / RATE)
        if left:
            os.remove(path)
            return self.error(400, "short-body", "Тело короче Content-Length")
        sha = digest.hexdigest()
        with LOCK:
            uploads = load_uploads()
            if any(u.get("sha256") == sha for u in uploads):
                os.remove(path)
                return self.error(409, "duplicate", "Такой файл уже есть в каталоге или на проверке")
            uploads.append({"id": upload, "client": client, "title": title, "tags": tags, "sha256": sha,
                            "name": query.get("name", [""])[0], "file": path, "size": size,
                            "type": "video" if mime.startswith("video/") else "image", "status": "pending",
                            "created": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")})
            with open(STATE, "w", encoding="utf-8") as f:
                json.dump(uploads, f, ensure_ascii=False, indent=2)
        print("upload", upload, mime, size, title, tags, path, flush=True)
        self.answer(201, {"id": upload, "status": "pending"})


print(f"http://127.0.0.1:{PORT}/catalog.json, uploads go to {INBOX}", flush=True)
http.server.ThreadingHTTPServer(("127.0.0.1", PORT), functools.partial(Handler, directory=ROOT)).serve_forever()
