#!/usr/bin/env python3
"""Pull deploy of LXC 131 from GitHub; wallpapers-deploy.timer runs it as root every 2 minutes.

One run:
  1. the SHA of refs/heads/main (git smart HTTP: the request `git ls-remote` makes);
  2. nothing to do when that SHA is deployed already or was rejected before;
  3. the check runs named "test" of that commit (GitHub API, no token): still running -> wait for the next run;
     the latest one did not succeed -> the SHA is rejected and never asked about again;
  4. the commit tarball -> a temporary directory -> `bash <dir>/server/install.sh <dir>`; on success the SHA is
     recorded as deployed, a failed install rejects it.
Network errors leave everything as it was: the next run tries again. Production changes only in step 4.

State in /var/lib/wallpapers-deploy: `deployed` (SHA), `rejected` (one SHA per line). server/install.sh removes
`deployed`, so after a manual install (server/deploy.sh) the next run puts main back.

The addresses come from the environment, for tests: WALLPAPERS_DEPLOY_GIT, WALLPAPERS_DEPLOY_API,
WALLPAPERS_DEPLOY_TARBALL (with {sha}), WALLPAPERS_DEPLOY_STATE.
"""
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request

REPO = "adyachenko/car-wallpapers"
BRANCH = "refs/heads/main"
CHECK = "test"
USER_AGENT = "wallpapers-deploy"
TIMEOUT = 30
MiB = 1 << 20
MAX_TARBALL = 64 * MiB
INSTALL_TIMEOUT = 900
SHA_RE = re.compile(r"[0-9a-f]{40}")


class DeployError(Exception):
    pass


def log(msg):
    print(msg, flush=True)


def get(url, limit, accept=None):
    headers = {"User-Agent": USER_AGENT, **({"Accept": accept} if accept else {})}
    with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=TIMEOUT) as r:
        data = r.read(limit + 1)
    if len(data) > limit:
        raise DeployError(f"{url}: more than {limit} bytes")
    return data


def remote_head(git_url):
    """SHA of BRANCH from the ref advertisement of git smart HTTP (pkt-lines)."""
    data = get(f"{git_url}/info/refs?service=git-upload-pack", 8 * MiB)
    pos = 0
    while pos + 4 <= len(data):
        try:
            n = int(data[pos:pos + 4], 16)
        except ValueError as e:
            raise DeployError(f"{git_url}: not a git ref advertisement") from e
        if n < 4:  # flush and delimiter packets
            pos += 4
            continue
        line = data[pos + 4:pos + n].split(b"\0")[0].rstrip(b"\n").decode("ascii", "replace")
        pos += n
        sha, _, ref = line.partition(" ")
        if ref == BRANCH and SHA_RE.fullmatch(sha):
            return sha
    raise DeployError(f"{git_url}: no {BRANCH}")


def tests_state(api_url, sha):
    """"pending", "success" or "failure (<conclusion>)" of the latest check run named CHECK."""
    url = f"{api_url}/commits/{sha}/check-runs?check_name={CHECK}&per_page=100"
    runs = json.loads(get(url, 4 * MiB, "application/vnd.github+json")).get("check_runs", [])
    runs = [r for r in runs if r.get("name") == CHECK]
    if not runs or any(r.get("status") != "completed" for r in runs):
        return "pending"
    latest = max(runs, key=lambda r: r.get("id", 0))
    return "success" if latest.get("conclusion") == "success" else f"failure ({latest.get('conclusion')})"


def fetch_tree(url, into):
    """Downloads and unpacks the tarball; returns its single top directory."""
    archive = into / "src.tar.gz"
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=TIMEOUT) as r, open(archive, "wb") as f:
        size = 0
        while block := r.read(MiB):
            size += len(block)
            if size > MAX_TARBALL:
                raise DeployError(f"{url}: more than {MAX_TARBALL} bytes")
            f.write(block)
    tree = into / "tree"
    try:
        with tarfile.open(archive, "r:gz") as t:
            t.extractall(tree, filter="data")
    except (tarfile.TarError, OSError, EOFError) as e:
        raise DeployError(f"{url}: bad tarball: {e}") from e
    tops = [d for d in tree.iterdir() if d.is_dir()]
    if len(tops) != 1 or not (tops[0] / "server/install.sh").is_file():
        raise DeployError(f"{url}: no <dir>/server/install.sh in the tarball")
    return tops[0]


class State:
    def __init__(self, path):
        self.dir = pathlib.Path(path)
        self.dir.mkdir(mode=0o700, parents=True, exist_ok=True)

    def deployed(self):
        try:
            return (self.dir / "deployed").read_text().strip()
        except FileNotFoundError:
            return ""

    def rejected(self):
        try:
            return set((self.dir / "rejected").read_text().split())
        except FileNotFoundError:
            return set()

    def set_deployed(self, sha):
        tmp = self.dir / "deployed.tmp"
        tmp.write_text(sha + "\n")
        os.replace(tmp, self.dir / "deployed")

    def reject(self, sha):
        with open(self.dir / "rejected", "a") as f:
            f.write(sha + "\n")


def run(git_url, api_url, tarball_url, state):
    """One run; returns what happened: current, rejected, pending, deployed."""
    sha = remote_head(git_url)
    if sha == state.deployed():
        return "current"
    if sha in state.rejected():
        return "rejected"
    tests = tests_state(api_url, sha)
    if tests == "pending":
        log(f"main is {sha}: tests are not finished yet, waiting")
        return "pending"
    if tests != "success":
        log(f"main is {sha}: tests {tests}, rejected, production stays as it is")
        state.reject(sha)
        return "rejected"
    tmp = pathlib.Path(tempfile.mkdtemp(prefix="deploy-", dir=state.dir))
    try:
        tree = fetch_tree(tarball_url.format(sha=sha), tmp)
        log(f"main is {sha}: tests passed, installing")
        r = subprocess.run(["bash", str(tree / "server/install.sh"), str(tree)], check=False,
                           timeout=INSTALL_TIMEOUT)
        if r.returncode:
            log(f"install.sh of {sha} exited {r.returncode}: rejected")
            state.reject(sha)
            return "rejected"
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    state.set_deployed(sha)
    log(f"deployed {sha}")
    return "deployed"


def main():
    env = os.environ.get
    try:
        run(env("WALLPAPERS_DEPLOY_GIT", f"https://github.com/{REPO}.git"),
            env("WALLPAPERS_DEPLOY_API", f"https://api.github.com/repos/{REPO}"),
            env("WALLPAPERS_DEPLOY_TARBALL", f"https://codeload.github.com/{REPO}/tar.gz/{{sha}}"),
            State(env("WALLPAPERS_DEPLOY_STATE", "/var/lib/wallpapers-deploy")))
    except (OSError, ValueError, DeployError, subprocess.TimeoutExpired) as e:
        log(f"deploy run failed, production stays as it is: {e}")
        sys.exit(1)


if __name__ == "__main__":
    main()
