#!/usr/bin/env python3
"""Upload backups to a private copy of sysmgrd and check which ones it keeps, lists and sends.

Requires Python 3, Node.js and openssl (sysmgrd makes its own certificate). No phone and no
network: the daemon listens on 127.0.0.1 only, and everything lives in a temporary folder.
"""
import base64
import calendar
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import shutil
import socket
import ssl
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
SOCKET_LINE = "const CONTROL_SOCKET_PATH = '/tmp/sysmgrd.sock';"
KEPT = re.compile(r"^sysmgr\.backup\.(\d{8}T\d{6})(\d{3})Z\.tar\.gz$")
AUTH = {"Authorization": "Basic " + base64.b64encode(b"tester:secret").decode()}
checks = 0


def check(condition, what):
    global checks
    checks += 1
    if not condition:
        raise AssertionError(what)


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Daemon:
    """A copy with a control socket of its own: starting the script as it is would take over the live one."""

    def __init__(self, folder, preload=""):
        self.folder = Path(folder)
        self.store = self.folder / "store"
        self.store.mkdir(exist_ok=True)
        self.latest = self.store / "sysmgr.backup.tar.gz"
        source = (ROOT / "sysmgrd/sysmgrd").read_text()
        assert source.count(SOCKET_LINE) == 1, "the control socket moved; this test must not touch the live one"
        script = self.folder / "sysmgrd"
        script.write_text(source.replace(SOCKET_LINE, f"const CONTROL_SOCKET_PATH = '{self.folder}/control.sock';"))
        shutil.copy(ROOT / "sysmgrd/apk-version.js", self.folder)
        self.port = free_port()
        self.log = self.folder / "log"
        command = ["node"]
        if preload:
            (self.folder / "preload.js").write_text(preload)
            command += ["-r", str(self.folder / "preload.js")]
        self.process = subprocess.Popen(
            command + [str(script), "--bindip=127.0.0.1", f"--bindport={self.port}", f"--log={self.log}",
                       "--users=tester:secret", f"--backupfile={self.latest}"],
            env={**os.environ, "TMPDIR": str(self.folder)},
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for _ in range(200):
            try:
                socket.create_connection(("127.0.0.1", self.port), 1).close()
                return
            except OSError:
                time.sleep(0.05)
        raise AssertionError("sysmgrd did not start")

    def __enter__(self):
        return self

    def __exit__(self, *ignored):
        self.process.terminate()
        self.process.wait(20)

    def request(self, method, body=None, headers=None, path="/backup"):
        context = ssl.create_default_context()
        context.check_hostname = False
        context.verify_mode = ssl.CERT_NONE
        connection = http.client.HTTPSConnection("127.0.0.1", self.port, timeout=20, context=context)
        try:
            connection.request(method, path, body, {**AUTH, **(headers or {})})
            response = connection.getresponse()
            return response.status, response.read(), response.headers
        finally:
            connection.close()

    def upload(self, body, digest=None):
        time.sleep(0.003)  # so that no two are from the same millisecond
        return self.request("PUT", body, {"X-Backup-Sha256": digest or hashlib.sha256(body).hexdigest()})[0]

    def listed(self):
        status, body, headers = self.request("GET", path="/backups")
        check(status == 200 and headers["Content-Type"].startswith("application/json"), "there is a list")
        return json.loads(body)["backups"]

    def sent(self, backup):
        """What the server sends for one entry of its list."""
        status, body, headers = self.request("GET", path="/backups/" + backup["id"])
        check(status == 200 and len(body) == backup["bytes"] == int(headers["Content-Length"]), "it is sent in full")
        return body

    def older(self):
        return [self.store / n for n in sorted((n for n in os.listdir(self.store) if KEPT.match(n)), reverse=True)]

    def contents(self):
        return [self.latest.read_bytes()] + [p.read_bytes() for p in self.older()]

    def everything(self):
        return {p.name: p.read_bytes() for p in self.store.iterdir() if p.is_file()}


def keeps_five(folder):
    with Daemon(folder) as d:
        check(d.request("GET")[0] == 404, "nothing to restore yet")
        check(d.listed() == [], "nor to choose from")
        strangers = ["sysmgr.backup.2026-10-10.tar.gz", "sysmgr.backup.tar.gz.old", "sysmgr.backup.20260102T030405Z.tar.gz",
                     "other.20260102T030405678Z.tar.gz", "sysmgr.backup.20260102T030405678Z.tar.gz.part"]
        for name in strangers:
            (d.store / name).write_text(name)
        (d.store / "sysmgr.backup.20200102T030405678Z.tar.gz").mkdir()
        for i in range(1, 9):
            check(d.upload(b"backup %d" % i) == 200, f"upload {i}")
            expected = [b"backup %d" % n for n in range(i, max(0, i - 5), -1)]
            check([d.latest.read_bytes()] + [p.read_bytes() for p in d.older() if p.is_file()] == expected,
                  f"after {i} uploads the newest five are there, newest first")
            status, body, headers = d.request("GET")
            check((status, body) == (200, b"backup %d" % i), "a restore gets the latest one")
            check(int(headers["Content-Length"]) == len(body), "its size is right")
            check([d.sent(b) for b in d.listed()] == expected, "each one can be chosen, the latest is listed first")
        files = [p for p in d.older() if p.is_file()]
        for path in files + [d.latest]:
            check(path.stat().st_mode & 0o777 == 0o600, "only the owner can read a backup")
            check(path.stat().st_nlink == 1, "no backup goes by two names")
        for path in files:
            second, millis = KEPT.match(path.name).groups()
            named = calendar.timegm(time.strptime(second, "%Y%m%dT%H%M%S")) * 1000 + int(millis)
            check(abs(path.stat().st_mtime * 1000 - named) < 1.01, "a kept backup is named after when it was made")
        for name in strangers:
            check((d.store / name).read_text() == name, f"{name} isn't one of ours and stays")
        check((d.store / "sysmgr.backup.20200102T030405678Z.tar.gz").is_dir(), "neither is a folder")

        listed = d.listed()
        times = [b["stored_at_ms"] for b in listed]
        check(times == sorted(times, reverse=True) and abs(times[0] / 1000 - time.time()) < 60, "newest first, by date")
        check(d.request("HEAD", path="/backups")[:2] == (200, b""), "the list can be asked about")
        for wrong in ("20200102T030405678Z", "nonsense", "", "../log", "..%2Flog", "sysmgr.backup.tar.gz", "2026-10-10"):
            check(d.request("GET", path="/backups/" + wrong)[0] in (200, 404) and
                  d.request("GET", path="/backups/" + wrong)[1] in (b"no such backup\n", b"sysmgrd\n",
                                                                    b"this backup is no longer on the server\n"),
                  f"{wrong!r} is no backup")
        check(d.request("DELETE", path="/backups/" + listed[1]["id"])[0] == 405, "the list only gives")
        check(d.request("GET", path="/backups", headers={"Authorization": "Basic eDp5"})[0] == 401, "to those who sign in")

        before = d.everything()
        check(d.upload(b"damaged", "0" * 64) == 400, "a damaged upload is refused")
        check(d.request("PUT", b"", {})[0] in (400, 413), "so is an empty one")
        with ssl._create_unverified_context().wrap_socket(socket.create_connection(("127.0.0.1", d.port), 5)) as s:
            s.sendall(("PUT /backup HTTP/1.1\r\nHost: x\r\nAuthorization: %s\r\nContent-Length: 1000\r\n\r\nhalf"
                       % AUTH["Authorization"]).encode())
            time.sleep(0.2)
        time.sleep(0.3)
        check(d.everything() == before, "a failed upload costs none of the kept backups")
        chosen = d.listed()
        check(d.upload(b"backup 9") == 200, "and the next one works")
        check([d.sent(b) for b in chosen[:4]] == [b"backup %d" % i for i in range(8, 4, -1)],
              "an id from before still means the same backup, also that of the one that was the latest")
        check(d.request("GET", path="/backups/" + chosen[4]["id"])[:2] ==
              (404, b"this backup is no longer on the server\n"), "the one that had to go is not mistaken for another")


def carries_on(folder):
    """What an earlier version, a copy by hand or a crash leaves behind."""
    with Daemon(folder) as d:
        d.latest.write_bytes(b"from the version before")
        made = 1760000000.25
        os.utime(d.latest, (made, made))
        check(d.upload(b"one") == 200, "upload")
        check(d.contents() == [b"one", b"from the version before"], "the only backup there was is kept")
        check(d.older()[0].name == "sysmgr.backup.20251009T085320250Z.tar.gz", "under its own date")

        # An old backup put back by hand has the date of the kept one it came from.
        shutil.copy2(d.older()[0], d.latest)
        check(d.upload(b"two") == 200, "upload")
        check(d.contents() == [b"two"] + [b"from the version before"] * 2, "both stay, under different names")
        check([d.sent(b) for b in d.listed()] == d.contents() and len({b["id"] for b in d.listed()}) == 3,
              "and can be told apart")

        # Cut off between giving the current backup its second name and storing the new one.
        stamp = time.strftime("%Y%m%dT%H%M%S", time.gmtime(d.latest.stat().st_mtime_ns // 10 ** 9))
        millis = d.latest.stat().st_mtime_ns // 10 ** 6 % 1000
        os.link(d.latest, d.store / f"sysmgr.backup.{stamp}{millis:03d}Z.tar.gz")
        check([d.sent(b) for b in d.listed()] == [b"two"] + [b"from the version before"] * 2, "it is listed once")
        check(d.upload(b"three") == 200, "upload")
        check(d.contents() == [b"three", b"two"] + [b"from the version before"] * 2, "it is kept once, not twice")

        d.latest.unlink()
        check([d.sent(b) for b in d.listed()] == [b"two"] + [b"from the version before"] * 2,
              "without the latest file the others are still there")
        check(d.request("GET")[1] == b"two", "and the newest of them is the latest")


def survives_removal(folder):
    """A backup that is being sent when newer ones push it out arrives whole."""
    with Daemon(folder) as d:
        big = os.urandom(30_000_000)
        check(d.upload(big) == 200, "upload")
        with ssl._create_unverified_context().wrap_socket(socket.create_connection(("127.0.0.1", d.port), 20)) as s:
            s.sendall(("GET /backups/%s HTTP/1.1\r\nHost: x\r\nAuthorization: %s\r\nConnection: close\r\n\r\n"
                       % (d.listed()[0]["id"], AUTH["Authorization"])).encode())
            data = s.recv(1000)
            for i in range(5):
                check(d.upload(b"newer %d" % i) == 200, "upload meanwhile")
            check(big[:9] not in [p.read_bytes()[:9] for p in d.older()], "it is gone from the folder")
            while True:
                chunk = s.recv(1 << 20)
                if not chunk:
                    break
                data += chunk
        check(data.split(b"\r\n\r\n", 1)[1] == big, "and still arrives in full")


def without_hard_links(folder):
    refuse = """const fs = require('fs');
fs.linkSync = () => { const e = new Error('no links here'); e.code = process.env.LINK_ERROR || 'EPERM'; throw e; };
const rename = fs.renameSync;
fs.renameSync = (from, to) => {
  if (from.includes('.upload-') && fs.readFileSync(from, 'utf8') === 'unlucky') throw new Error('disk trouble');
  return rename(from, to);
};
"""
    with Daemon(folder, refuse) as d:
        for i in range(1, 8):
            check(d.upload(b"backup %d" % i) == 200, f"upload {i} without hard links")
        kept = [b"backup %d" % i for i in range(7, 2, -1)]
        check(d.contents() == kept, "five are kept there too")
        check(d.upload(b"unlucky") == 500, "the new backup can't be put in place")
        check(d.contents() == kept, "then the one before it is the latest again")
        check(d.request("GET")[1] == b"backup 7", "and can be restored")


if __name__ == "__main__":
    for test in (keeps_five, carries_on, survives_removal, without_hard_links):
        with tempfile.TemporaryDirectory(prefix="sysmgr-backup-test-") as temporary:
            test(temporary)
    print(f"OK, {checks} checks")
