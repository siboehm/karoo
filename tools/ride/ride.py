#!/usr/bin/env python3
"""Your rides, from the Karoo's USB cable to Strava.

    python3 tools/ride/ride.py pull              copy new ride logs from the Karoo (USB, needs adb)
    python3 tools/ride/ride.py list              the rides in those logs, newest first
    python3 tools/ride/ride.py tcx [RIDE ...]    write a .tcx file for these rides (none named: for all)
    python3 tools/ride/ride.py auth              once: connect your own Strava API application
    python3 tools/ride/ride.py upload RIDE ...   send these rides to Strava

RIDE is the number or the name from `list`, or `last`. When an upload did not end clearly:

    python3 tools/ride/ride.py check RIDE        ask Strava what became of it
    python3 tools/ride/ride.py settle RIDE there|not-there    tell this program what you saw on Strava

Nothing is changed on the Karoo, and nothing is uploaded except by `upload`. README.md beside this file has the rest.
Python 3.9+, standard library only.
"""
import argparse
import getpass
import http.server
import os
import re
import secrets
import shutil
import subprocess
import sys
import time
import urllib.parse
import webbrowser

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import ridelog                        # noqa: E402
import strava                         # noqa: E402
import tcx                            # noqa: E402

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
REMOTE = "/sdcard/Android/data/dev.karooride/files/rides"
SPORTS = ("Ride", "MountainBikeRide", "GravelRide", "EBikeRide", "EMountainBikeRide", "VirtualRide")
AUTH_PORT = 8723


# ---- adb ----

def find_adb(given=None):
    """The adb program: the one named, the one on the PATH, or the one where Android's tools are usually installed."""
    exe = "adb.exe" if os.name == "nt" else "adb"
    roots = [os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"),
             os.path.join(os.environ.get("LOCALAPPDATA") or "", "Android", "Sdk") if os.name == "nt" else None,
             os.path.expanduser("~/Library/Android/sdk"), os.path.expanduser("~/Android/Sdk"), os.path.expanduser("~/Android/sdk"),
             "/opt/homebrew/share/android-commandlinetools", "/usr/local/share/android-commandlinetools"]
    for path in [given, shutil.which("adb")] + [os.path.join(r, "platform-tools", exe) for r in roots if r]:
        if path and os.path.isfile(path):
            return path
    raise strava.Problem("adb was not found. Install Android's platform-tools "
                         "(https://developer.android.com/tools/releases/platform-tools) or name it with --adb")


class Adb:
    def __init__(self, path, serial=None):
        self.command = [path] + (["-s", serial] if serial else [])

    def run(self, *args):
        r = subprocess.run(self.command + list(args), stdin=subprocess.DEVNULL, capture_output=True)
        out, err = r.stdout.decode("utf-8", "replace"), r.stderr.decode("utf-8", "replace")
        if r.returncode != 0:
            if "unauthorized" in err:
                raise strava.Problem("The Karoo does not trust this computer yet: confirm the question on its screen, then try again.")
            if "more than one" in err:
                raise strava.Problem("More than one device is connected. Choose one with --serial (`adb devices` lists them).")
            if "no devices" in err or "not found" in err or "offline" in err:
                raise strava.Problem("No Karoo found. Is it on, on the cable, and is USB debugging switched on?")
            raise strava.Problem("adb failed: %s" % (err or out).strip()[:300])
        return out


def pull(adb, directory):
    """Copies the logs that are new or have grown. A copy here is only ever replaced by a longer one that begins with
    the same bytes. All are fetched first and put in place together: half a ride must not look like a whole one when
    the cable is pulled out in between. Returns (new, grown, names kept because the bytes differ)."""
    os.makedirs(directory, exist_ok=True)
    fetched, kept, names = [], [], []
    for line in adb.run("ls", REMOTE).splitlines():
        f = line.split(None, 3)                      # mode, size and date in hex, then the name
        if len(f) != 4 or f[0][-4:-2] != "81" or not ridelog.NAME_RE.match(f[3]):
            continue                                 # mode ..81xx is a plain file; other names are not the app's
        names.append(f[3])
        here = os.path.join(directory, f[3])
        have = os.path.getsize(here) if os.path.isfile(here) else -1
        if int(f[1], 16) > have:
            adb.run("pull", "%s/%s" % (REMOTE, f[3]), here + ".part")
            if have > 0 and not begins_with(here + ".part", here):
                os.remove(here + ".part")
                kept.append(f[3])
            else:
                fetched.append((here, have < 0))
    if not names:
        raise strava.Problem("There are no ride logs on this Karoo. Is the app installed, and has it been started once?")
    for here, _ in fetched:
        os.replace(here + ".part", here)
    # The newest log's date says when the Karoo was last read; that is how `list` knows that a ride is over.
    for name in sorted(names)[-1:]:
        if os.path.isfile(os.path.join(directory, name)):
            os.utime(os.path.join(directory, name))
    return sum(new for _, new in fetched), sum(not new for _, new in fetched), kept


def begins_with(longer, shorter):
    with open(longer, "rb") as a, open(shorter, "rb") as b:
        while True:
            piece = b.read(1 << 20)
            if not piece:
                return True
            if a.read(len(piece)) != piece:
                return False


# ---- printing ----

def hm(seconds):
    return "%d:%02d:%02d" % (seconds // 3600, seconds // 60 % 60, seconds % 60)


def summary(number, ride, uploads):
    t = ride.totals()
    entry = uploads.covering(ride)
    start = time.strftime("%Y-%m-%d %H:%M", time.localtime(ride.start_ms / 1000))
    watts = "%4.0f W  NP %3.0f W" % (t["avg_power_w"], t["np_w"] or 0) if t["avg_power_w"] is not None else "   no power   "
    note = [w for w in ("indoor" if ride.indoor else "", "" if ride.finished else "NOT FINISHED", entry[1]["state"] if entry else "") if w]
    return "%3d  %s  %s  %6.1f km  %s moving  %s  %5.0f m up  %s" % (
        number, ride.id, start, t["distance_m"] / 1000, hm(t["moving_s"]), watts, t["ascent_m"], ", ".join(note))


def choose(rides, names):
    """The rides named by number (1 = newest), by id, or `last`."""
    newest, out = rides[::-1], []
    for name in names:
        found = [r for i, r in enumerate(newest, 1) if name in (str(i), r.id) or (name == "last" and i == 1)]
        if not found:
            raise strava.Problem("There is no ride \"%s\". `ride.py list` shows what there is." % name)
        out += [r for r in found if r not in out]
    return out


# ---- connecting to Strava ----

def authorise(client, out=print, open_browser=webbrowser.open, ask=input, ask_secret=getpass.getpass, paste=False):
    out("""You need your own Strava API application. Make it once at https://www.strava.com/settings/api
  - "Authorization Callback Domain": localhost
  - the other fields can hold anything
Then copy its Client ID and Client Secret from that page to here. They are kept in
  %s
and go nowhere but to Strava.""" % client.token_path)
    client_id = ask("Client ID: ").strip()
    secret = ask_secret("Client Secret (not shown while you type): ").strip()
    if not re.fullmatch(r"\d{1,12}", client_id) or not re.fullmatch(r"[0-9a-zA-Z]{10,100}", secret):
        raise strava.Problem("That does not look like a Client ID (digits) and a Client Secret.")
    state = secrets.token_urlsafe(16)
    url = client.authorise_url(client_id, "http://localhost:%d/" % AUTH_PORT, state)
    if paste:
        out("Open this address, allow the upload, and copy the address of the page you land on (it does not load):\n" + url)
        query = urllib.parse.urlsplit(ask("Address: ").strip()).query
    else:
        out("Your browser opens now. Allow the upload there. If it does not open, go to:\n" + url)
        query = wait_for_browser(lambda: open_browser(url))
    got = {k: v[0] for k, v in urllib.parse.parse_qs(query).items()}
    if got.get("state") != state:
        raise strava.Problem("That answer does not belong to this attempt. Run auth again.")
    if not got.get("code"):
        raise strava.Problem("Strava was not given permission (%s)." % got.get("error", "no code"))
    client.exchange(client_id, secret, got["code"], got.get("scope", ""))
    out("Connected. Nothing has been uploaded.")


def wait_for_browser(begin, timeout=300):
    """Strava sends the browser back to this computer with the code in the address; a small web server takes it."""
    seen = []

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            query = urllib.parse.urlsplit(self.path).query
            ours = "state=" in query
            self.send_response(200 if ours else 404)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.end_headers()
            self.wfile.write(b"Done. You can close this page and go back to the terminal." if ours else b"")
            if ours:
                seen.append(query)

        def log_message(self, *args):                # would print the code
            pass

    with http.server.HTTPServer(("127.0.0.1", AUTH_PORT), Handler) as server:
        server.timeout = 1
        begin()
        until = time.time() + timeout
        while not seen and time.time() < until:
            server.handle_request()
    if not seen:
        raise strava.Problem("No answer from the browser within %d minutes. Try again, or use: ride.py auth --paste" % (timeout // 60))
    return seen[0]


# ---- commands ----

def main(argv=None, client=None, out=print):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--rides", default=os.path.join(REPO, "rides"), help="where logs and .tcx files are kept (default: rides/ in the repo)")
    ap.add_argument("--sea-level", type=float, default=float(os.environ.get("KAROO_SEA_LEVEL") or 0), metavar="M",
                    help="metres to add to GPS heights to get heights above the sea; see README.md (only moves the profile up or down)")
    sub = ap.add_subparsers(dest="command", required=True, metavar="COMMAND")
    p = sub.add_parser("pull", help="copy new ride logs from the Karoo")
    p.add_argument("--adb", help="the adb program, if it is not found by itself")
    p.add_argument("--serial", help="which device, if several are connected")
    sub.add_parser("list", help="show the rides")
    sub.add_parser("tcx", help="write .tcx files").add_argument("ride", nargs="*")
    p = sub.add_parser("auth", help="connect to Strava (once)")
    p.add_argument("--paste", action="store_true", help="paste the address by hand instead of catching the browser")
    p = sub.add_parser("upload", help="send rides to Strava")
    p.add_argument("ride", nargs="+")
    p.add_argument("--sport", default="Ride", choices=SPORTS)
    p.add_argument("--unfinished", action="store_true", help="also a ride that may still go on")
    sub.add_parser("check", help="ask Strava about an upload").add_argument("ride")
    p = sub.add_parser("settle", help="say whether a doubtful upload is on Strava")
    p.add_argument("ride")
    p.add_argument("answer", choices=("there", "not-there"))
    a = ap.parse_args(argv)
    client = client or strava.Strava()
    uploads = strava.Uploads(client.directory)
    raw = os.path.join(a.rides, "raw")
    try:
        if a.command == "pull":
            new, grown, kept = pull(Adb(find_adb(a.adb), a.serial), raw)
            out("%d new logs, %d grown, in %s" % (new, grown, raw))
            for name in kept:
                out("NOT COPIED: %s differs from the copy here, which was kept" % name)
            return 0
        if a.command == "auth":
            authorise(client, out, paste=a.paste)
            return 0
        logs, rides = ridelog.load(raw, a.sea_level)
        if a.command in ("check", "settle"):
            ride_id = a.ride if a.ride in uploads.all() else choose(rides, [a.ride])[0].id
            if a.command == "check":
                ok, words = client.check(ride_id, uploads)
                out(words)
                return 0 if ok else 1
            with strava.locked(client.directory):
                if ride_id not in uploads.all():
                    raise strava.Problem("%s was not uploaded from here." % ride_id)
                if a.answer == "there":
                    uploads.put(ride_id, state="duplicate", why="seen there by you")
                else:
                    uploads.remove(ride_id)
            out("Noted. %s" % ("It will not be sent again." if a.answer == "there" else "It can be uploaded again."))
            return 0
        if a.command == "list":
            for i, r in reversed(list(enumerate(rides[::-1], 1))):
                out(summary(i, r, uploads))
            if not rides:
                out("No rides in %s. Run `ride.py pull` with the Karoo on the cable." % raw)
            if logs.simulated:
                out("(%d logs of simulated rides left out)" % len(logs.simulated))
            return 0
        chosen = choose(rides, a.ride) if a.ride else rides
        if a.command == "tcx":
            os.makedirs(os.path.join(a.rides, "tcx"), exist_ok=True)
            for r in chosen:
                path = os.path.join(a.rides, "tcx", "ride-%s.tcx" % r.id)
                with open(path, "w", encoding="utf-8", newline="\n") as f:
                    f.write(tcx.build(r))
                out(path + ("" if r.finished else "   (NOT FINISHED: the ride may go on)"))
            return 0
        failed = 0
        for r in chosen:
            if not r.finished and not a.unfinished:
                out("Not sent: %s may not be over (no END RIDE, and under two hours had passed when the Karoo was last read). "
                    "Run `ride.py pull` again, or add --unfinished." % r.id)
                failed += 1
                continue
            ok, words = client.upload(r, tcx.build(r).encode("utf-8"), a.sport, uploads)
            out(words)
            failed += not ok
        return 1 if failed else 0
    except strava.Problem as e:
        out(str(e))
        return 1


if __name__ == "__main__":
    sys.exit(main())
