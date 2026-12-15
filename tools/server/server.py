#!/usr/bin/env python3
"""A small server for the Karoo: takes its ride logs out of a Backblaze B2 bucket and puts routes and updates in.

    python3 tools/server/server.py setup           once, with the Karoo on the cable: keys, and the Karoo's configuration
    python3 tools/server/server.py run             one pass: fetch logs, publish what changed (a timer does this)
    python3 tools/server/server.py status          what the last pass did
    python3 tools/server/server.py offer FILE.apk  offer a build of the app to the Karoo
    python3 tools/server/server.py withdraw        take the offer back

README.md beside this file says how to set it up. Nobody needs a server: see WITHOUT-A-SERVER.md.
Linux or macOS, Python 3.9+, the openssl program; for `setup` adb, for `offer` Android's build-tools and Java.
"""
import argparse
import datetime
import fcntl
import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
sys.path[:0] = [HERE, os.path.join(REPO, "tools", "ride")]
import b2                             # noqa: E402
import fetch                          # noqa: E402
import ota                            # noqa: E402
import publish                        # noqa: E402
import wire                           # noqa: E402
from ride import Adb, find_adb        # noqa: E402
from strava import Problem            # noqa: E402

HOME = os.path.expanduser(os.environ.get("KAROO_SERVER_HOME") or "~/.config/karoo-server")
FILES = "/sdcard/Android/data/dev.karooride/files"


class Config:
    """The configuration file, and the files that are kept beside it: keys, state, the build on offer."""

    def __init__(self, home=HOME):
        self.home = home
        path = os.path.join(home, "config.json")
        try:
            mode = os.stat(path).st_mode
            with open(path, encoding="utf-8") as f:
                c = json.load(f)
            self.bucket = c["bucket"]
            self.keys = {k: (c[k]["id"], c[k]["key"]) for k in ("server_key", "device_key", "device_read_key")}
            self.rides, self.routes, self.workouts = (os.path.expanduser(c[k]) if c.get(k) else None for k in ("rides", "routes", "workouts"))
            self.ftp, self.build_tools = c.get("ftp"), c.get("build_tools")
            if not self.rides or self.ftp is not None and not (isinstance(self.ftp, int) and 100 <= self.ftp <= 600):
                raise ValueError("rides or ftp")
        except FileNotFoundError:
            raise Problem("There is no %s. Copy tools/server/config.example.json there and fill it in." % path) from None
        except (OSError, ValueError, KeyError, TypeError) as e:
            raise Problem("%s cannot be used (%s: %s)" % (path, type(e).__name__, e)) from None
        if stat.S_IMODE(mode) & 0o077:
            raise Problem("%s holds keys and others can read it. Run: chmod 600 %s" % (path, path))
        self.logs = os.path.join(self.rides, "raw")      # the same folders as tools/ride uses
        self.server_private, self.server_public = os.path.join(home, "server_private.pem"), os.path.join(home, "server_public.pem")
        self.device_public = os.path.join(home, "device_public.pem")
        self.published, self.last = os.path.join(home, "published.json"), os.path.join(home, "last.json")
        self.ota = os.path.join(home, "ota")


def make_key(path):
    """An RSA key pair: the private half at `path`, readable by its owner alone."""
    old = os.umask(0o077)
    try:
        if wire.openssl(["genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:3072", "-out", path]) is None:
            raise Problem("openssl could not make a key")
    finally:
        os.umask(old)


def setup(c, adb, out=print):
    """Makes our key pair if there is none, fetches the Karoo's public key, and gives the Karoo its configuration. Safe to
    repeat. Prints no key."""
    if not os.path.exists(c.server_private):
        make_key(c.server_private)
        out("made the server's key pair")
    if wire.openssl(["pkey", "-in", c.server_private, "-pubout", "-out", c.server_public]) is None:
        raise Problem("%s is not a key openssl can read" % c.server_private)
    with open(c.server_public, encoding="ascii") as f:
        public = f.read()
    if any(not x for pair in c.keys.values() for x in pair):
        raise Problem("The three application keys are not all filled in in config.json.")
    with tempfile.TemporaryDirectory() as tmp:
        path = os.path.join(tmp, "drop.json")
        with open(path, "w", encoding="utf-8") as f:
            json.dump({"format": wire.VERSION, "bucket": c.bucket, "authorizeUrl": b2.AUTHORIZE_URL,
                       "keyId": c.keys["device_key"][0], "applicationKey": c.keys["device_key"][1],
                       "readKeyId": c.keys["device_read_key"][0], "readApplicationKey": c.keys["device_read_key"][1], "publicKey": public}, f)
        adb.run("push", path, FILES + "/drop.json")
        out("the Karoo has its configuration")
        # The app makes its own key pair when it starts and finds a configuration.
        try:
            adb.run("pull", FILES + "/drop_device_public.pem", os.path.join(tmp, "device.pem"))
        except Problem:
            out("The Karoo has not made its own key yet. Restart the app (or the Karoo), wait a minute, and run setup once more.")
            return False
        if wire.openssl(["pkey", "-pubin", "-in", os.path.join(tmp, "device.pem"), "-noout"]) is None:
            raise Problem("What the Karoo has as its public key is not one.")
        shutil.copyfile(os.path.join(tmp, "device.pem"), c.device_public)
    out("ready. If you have changed a key, restart the app. Next: server.py run")
    return True


def run(c, bucket, now=None, out=print):
    """One pass. Returns True when nothing went wrong."""
    now = time.time() if now is None else now
    last = {"at": datetime.datetime.fromtimestamp(now).astimezone().isoformat(timespec="seconds"), "problems": {}}
    try:
        got = fetch.fetch(bucket, c.logs, c.server_private)
        last.update(appended=got["appended"], logs=got["logs"], problems=got["problems"])
        if not os.path.isfile(c.device_public):
            last["problems"]["no_device_key"] = ["run setup again; until then nothing is sent to the Karoo"]
        else:
            skipped = []
            plain = publish.routes(c.routes, skipped)
            files, listed = publish.workouts(c.workouts, datetime.date.fromtimestamp(now), skipped)
            plain.update(files)
            plain["settings.json"] = publish.compact({"ftp": c.ftp} if c.ftp else {})
            plain["ack.json"] = publish.acknowledgement(c.logs)
            plain.update(ota.content(c.ota))
            s = publish.publish(bucket, plain, listed, c.published, c.device_public, c.server_private, int(now * 1000))
            last.update(seq=s["seq"], objects=len(s["objects"]), uploaded=s["uploaded"], deleted=s["deleted"])
            if skipped:
                last["problems"]["not_sent"] = skipped
    except b2.B2Error as e:
        last["problems"]["bucket"] = ["%s %s" % (e.status, e.code)]
    publish.write_json(c.last, last)
    out(describe(last))
    return not last["problems"]


def describe(last):
    lines = ["%s  %d bytes of logs received (%s)" % (last["at"], last.get("appended", 0), ", ".join(last.get("logs", [])) or "nothing new")]
    if "seq" in last:
        lines.append("%d objects for the Karoo, %d uploaded, %d old ones deleted, manifest %d" % (last["objects"], last["uploaded"], last["deleted"], last["seq"]))
    lines += ["PROBLEM %s: %s" % (word, ", ".join(what[:5])) for word, what in sorted(last["problems"].items())]
    return "\n".join(lines)


def commit_of_repo():
    git = lambda *a: subprocess.run(("git", "-C", REPO) + a, capture_output=True, text=True).stdout.strip()
    if git("status", "--porcelain", "--untracked-files=no"):
        raise ota.Refused("there are uncommitted changes; a build must be one commit")
    return git("rev-parse", "--short=10", "HEAD")


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="command", required=True, metavar="COMMAND")
    p = sub.add_parser("setup", help="make keys and configure the Karoo")
    p.add_argument("--adb", help="the adb program, if it is not found by itself")
    p.add_argument("--serial", help="which device, if several are connected")
    sub.add_parser("run", help="one pass")
    sub.add_parser("status", help="what the last pass did")
    sub.add_parser("offer", help="offer a build of the app").add_argument("apk")
    sub.add_parser("withdraw", help="take the offer back")
    a = ap.parse_args(argv)
    try:
        c = Config()
        if a.command == "setup":
            return 0 if setup(c, Adb(find_adb(a.adb), a.serial)) else 1
        if a.command == "status":
            try:
                with open(c.last, encoding="utf-8") as f:
                    print(describe(json.load(f)))
            except FileNotFoundError:
                print("no pass yet")
            entry = ota.load(c.ota)
            print("app on offer: build %d (%s)" % (entry["version_code"], entry["commit"]) if entry.get("on_offer") else "no app on offer")
            return 0
        if a.command == "offer":
            entry = ota.offer(a.apk, commit_of_repo(), c.ota, ota.apk_facts(a.apk, ota.build_tools(c.build_tools)))
            print("build %d (%s) is on offer from the next pass on" % (entry["version_code"], entry["commit"]))
            return 0
        if a.command == "withdraw":
            print("withdrawn; gone from the bucket with the next pass" if ota.withdraw(c.ota) else "nothing was on offer")
            return 0
        if not os.path.isfile(c.server_private):
            raise Problem("There is no key pair yet. Run setup first.")
        with open(os.path.join(c.home, "lock"), "w") as lock:
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                print("another pass is running")
                return 0
            try:
                bucket = b2.Bucket(*c.keys["server_key"], c.bucket)
            except b2.B2Error as e:
                raise Problem("The bucket cannot be opened (%s %s)" % (e.status, e.code)) from None
            return 0 if run(c, bucket) else 1
    except (Problem, ota.Refused) as e:
        print(e)
        return 1


if __name__ == "__main__":
    sys.exit(main())
