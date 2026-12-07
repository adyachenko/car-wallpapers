"""Tests for autodeploy against a fake GitHub: python3 -m unittest -v server/test_autodeploy.py"""
import http.server
import io
import json
import pathlib
import shutil
import sys
import tarfile
import tempfile
import threading
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import autodeploy  # noqa: E402

A, B = "a" * 40, "b" * 40


def pkt(line):
    data = line.encode()
    return f"{len(data) + 4:04x}".encode() + data


class FakeGitHub(http.server.ThreadingHTTPServer):
    """main -> self.head; check runs -> self.runs[sha]; tarballs -> self.tarballs[sha] (None: answer 500)."""

    def __init__(self):
        super().__init__(("127.0.0.1", 0), FakeHandler)
        self.head, self.runs, self.tarballs, self.requests = A, {}, {}, []


class FakeHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        s = self.server
        s.requests.append(self.path)
        if self.path == "/repo.git/info/refs?service=git-upload-pack":
            body = (pkt("# service=git-upload-pack\n") + b"0000"
                    + pkt(f"{'c' * 40} HEAD\0multi_ack symref=HEAD:refs/heads/main\n")
                    + pkt(f"{'d' * 40} refs/heads/feature\n") + pkt(f"{s.head} refs/heads/main\n") + b"0000")
        elif self.path.startswith("/api/commits/"):
            sha = self.path.split("/")[3]
            body = json.dumps({"total_count": len(s.runs.get(sha, [])), "check_runs": s.runs.get(sha, [])}).encode()
        elif self.path.startswith("/tar/") and s.tarballs.get(self.path[5:]):
            body = s.tarballs[self.path[5:]]
        else:
            self.send_response(500)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def run(name, status="completed", conclusion="success", run_id=1):
    return {"id": run_id, "name": name, "status": status, "conclusion": conclusion if status == "completed" else None}


class DeployTest(unittest.TestCase):
    def setUp(self):
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix="autodeploy-test-"))
        self.installed = self.tmp / "installed.log"
        self.gh = FakeGitHub()
        threading.Thread(target=self.gh.serve_forever, daemon=True).start()
        base = f"http://127.0.0.1:{self.gh.server_address[1]}"
        self.urls = (f"{base}/repo.git", f"{base}/api", base + "/tar/{sha}")
        self.state = autodeploy.State(self.tmp / "state")

    def tearDown(self):
        self.gh.shutdown()
        self.gh.server_close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def tarball(self, sha, exit_code=0):
        """A tarball like codeload's: one top directory; its install.sh logs the commit it was run from."""
        script = f'#!/bin/bash\necho "$(cat "$1/commit") $1" >> {self.installed}\nexit {exit_code}\n'
        buf = io.BytesIO()
        with tarfile.open(fileobj=buf, mode="w:gz") as t:
            for name, data in ((f"car-wallpapers-{sha}/server/install.sh", script), (f"car-wallpapers-{sha}/commit", sha)):
                info = tarfile.TarInfo(name)
                info.size, info.mode = len(data.encode()), 0o755
                t.addfile(info, io.BytesIO(data.encode()))
        self.gh.tarballs[sha] = buf.getvalue()

    def tick(self):
        return autodeploy.run(*self.urls, self.state)

    def installs(self):
        return [ln.split()[0] for ln in self.installed.read_text().splitlines()] if self.installed.exists() else []

    def api_calls(self):
        return sum(1 for p in self.gh.requests if p.startswith("/api/"))

    def test_remote_head_is_main(self):
        self.assertEqual(autodeploy.remote_head(self.urls[0]), A)

    def test_passed_tests_deploy_once(self):
        self.gh.runs[A] = [run("lint", conclusion="failure"), run("test")]
        self.tarball(A)
        self.assertEqual(self.tick(), "deployed")
        self.assertEqual(self.installs(), [A])
        self.assertEqual(self.state.deployed(), A)
        calls = self.api_calls()
        self.assertEqual(self.tick(), "current")
        self.assertEqual((self.installs(), self.api_calls()), ([A], calls))
        self.assertEqual([p for p in (self.tmp / "state").iterdir() if p.is_dir()], [])  # the tree is gone

    def test_running_tests_are_waited_for(self):
        self.tarball(A)
        self.assertEqual(self.tick(), "pending")  # no check run yet
        self.gh.runs[A] = [run("test", status="in_progress")]
        self.assertEqual(self.tick(), "pending")
        self.assertEqual((self.installs(), self.state.deployed()), ([], ""))
        self.gh.runs[A] = [run("test")]
        self.assertEqual(self.tick(), "deployed")
        self.assertEqual(self.installs(), [A])

    def test_failed_tests_are_rejected_once(self):
        self.state.set_deployed(B)
        self.gh.runs[A] = [run("test", conclusion="failure")]
        self.tarball(A)
        self.assertEqual(self.tick(), "rejected")
        calls = self.api_calls()
        self.assertEqual(self.tick(), "rejected")
        self.assertEqual(self.api_calls(), calls)  # the rejected SHA is not asked about again
        self.assertEqual((self.installs(), self.state.deployed()), ([], B))
        self.assertFalse(any(p.startswith("/tar/") for p in self.gh.requests))

    def test_latest_rerun_decides(self):
        self.gh.runs[A] = [run("test", conclusion="failure", run_id=1), run("test", run_id=2)]
        self.tarball(A)
        self.assertEqual(self.tick(), "deployed")

    def test_download_error_leaves_production(self):
        self.state.set_deployed(B)
        self.gh.runs[A] = [run("test")]
        with self.assertRaises(OSError):
            self.tick()  # no tarball: 500
        self.gh.tarballs[A] = b"not a tarball"
        with self.assertRaises(autodeploy.DeployError):
            self.tick()
        self.assertEqual((self.installs(), self.state.deployed(), self.state.rejected()), ([], B, set()))
        self.tarball(A)  # the next run tries again
        self.assertEqual(self.tick(), "deployed")

    def test_failed_install_is_rejected(self):
        self.state.set_deployed(B)
        self.gh.runs[A] = [run("test")]
        self.tarball(A, exit_code=1)
        self.assertEqual(self.tick(), "rejected")
        self.assertEqual((self.installs(), self.state.deployed()), ([A], B))
        self.assertEqual(self.tick(), "rejected")
        self.assertEqual(self.installs(), [A])
        self.gh.head = B  # a new commit on main is looked at as usual
        self.state.set_deployed(A)
        self.gh.runs[B] = [run("test")]
        self.tarball(B)
        self.assertEqual(self.tick(), "deployed")


if __name__ == "__main__":
    unittest.main()
