"""`python3 -m unittest` in this directory. No Karoo and no Strava needed: the rides are invented ones along the demo
route (app/src/test/route.json), the Karoo is a small script that answers like adb, and Strava is a server on localhost."""
import contextlib
import http.server
import io
import json
import math
import os
import random
import stat
import sys
import tempfile
import threading
import time
import unittest
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import ride                           # noqa: E402
import ridelog                        # noqa: E402
import strava                         # noqa: E402
import tcx                            # noqa: E402

T0 = 1_750_000_000_000                # any date will do
with open(os.path.join(ride.REPO, "app", "src", "test", "route.json"), encoding="utf-8") as f:
    POINTS = json.load(f)["points"]


# ---- invented logs ----

def at(metres):
    """(lat, lon, height) at a distance along the demo route."""
    for a, b in zip(POINTS, POINTS[1:]):
        if a[3] <= metres <= b[3]:
            w = (metres - a[3]) / (b[3] - a[3])
            return tuple(a[i] + (b[i] - a[i]) * w for i in range(3))
    return tuple(POINTS[-1][:3])


def pressure(height):
    return 1013.25 * (1 - height / 44330.0) ** (1 / 0.1903)


def u16(n):
    return "%02x%02x" % (n & 0xff, n >> 8 & 0xff)


def riding(first, last, speed=5.0, watts=200, bpm=140, start_m=0.0, sacc=0.3):
    """One line of each kind a second: riding up the route at a steady speed, 60 turns of the cranks a minute."""
    out = []
    for s in range(first, last + 1):
        lat, lon, height = at(start_m + (s - first) * speed)
        out += [(s, "gps %.6f %.6f alt=%.1f acc=3.0 spd=%.2f brg=90 sacc=%.2f bacc=5" % (lat, lon, height, speed, sacc)),
                (s + 0.1, "baro %.3f" % (pressure(height) + 2.0)),              # 2 hPa: the day's weather
                (s + 0.2, "power 2a63 2000" + u16(watts(s) if callable(watts) else watts) + u16(s) + u16(s * 1024)),
                (s + 0.3, "hr 2a37 00%02x" % bpm)]
    return out


def standing(first, last):
    lat, lon, height = at(0)
    return [(s, "gps %.6f %.6f alt=%.1f acc=4.0 spd=0.00 brg=0 sacc=0.40 bacc=90" % (lat, lon, height)) for s in range(first, last + 1)]


class Folder(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = tmp.name
        self.raw = os.path.join(tmp.name, "rides", "raw")
        os.makedirs(self.raw)

    def log(self, name, lines, copied_at=None):
        """A log file; `copied_at`: when it was copied from the Karoo, seconds from T0 (default: at its last line)."""
        lines = sorted(lines, key=lambda line: line[0])
        path = os.path.join(self.raw, "ride-20250615-%s.log" % name)
        with open(path, "w", encoding="utf-8", newline="\n") as f:
            f.write("".join("%d %s\n" % (T0 + int(1000 * s), body) for s, body in lines))
        when = T0 / 1000 + (lines[-1][0] if copied_at is None else copied_at)
        os.utime(path, (when, when))
        return path

    def rides(self, sea=0.0):
        return ridelog.load(self.raw, sea)[1]

    def spans(self):
        return [((r.start_ms - T0) // 1000, (r.end_ms - T0) // 1000, r.finished) for r in self.rides()]


class Cutting(Folder):
    def test_the_button_ends_a_ride_and_two_hours_do(self):
        self.log("100000", [(0, "start version=1")] + riding(10, 700) + [(720, "ride end (button) dist=3450 moving=691 ascent=5 descent=0")]
                 + riding(800, 1500) + riding(1500 + 7100, 9300) + riding(9300 + 7300, 17200))
        self.assertEqual(self.spans(), [(10, 700, True), (800, 9300, True), (16600, 17200, False)])

    def test_the_button_pressed_while_rolling(self):
        self.log("100000", riding(10, 700) + [(400.5, "ride end (button) dist=1 moving=1 ascent=0 descent=0")])
        self.assertEqual(self.spans(), [(10, 400, True), (401, 700, False)])

    def test_a_late_end_by_the_app_is_about_the_ride_before(self):
        # The Karoo slept; it writes the end of yesterday's ride a minute into today's.
        self.log("100000", riding(10, 700))
        self.log("200000", riding(40_000, 41_000) + [(40_060, "ride end (after 654 min standing) dist=1 moving=1 ascent=0 descent=0")])
        self.assertEqual(self.spans(), [(10, 700, True), (40_000, 41_000, False)])

    def test_continue_previous_takes_the_end_back(self):
        self.log("100000", riding(10, 700) + [(720, "ride end (button) dist=1 moving=1 ascent=0 descent=0"),
                                              (9000, "ride continue-previous 1,2,3 now dist=1 moving=1")] + riding(9010, 9900))
        self.assertEqual(self.spans(), [(10, 9900, False)])

    def test_a_ride_over_two_files_is_one(self):
        self.log("100000", riding(10, 700))
        self.log("101200", [(705, "start version=1")] + riding(710, 1500, start_m=3500))
        self.assertEqual(self.spans(), [(10, 1500, False)])

    def test_finished_once_the_karoo_was_read_two_hours_later(self):
        path = self.log("100000", riding(10, 700), copied_at=700 + 7100)
        self.assertEqual(self.spans(), [(10, 700, False)])
        os.utime(path, (T0 / 1000 + 8000, T0 / 1000 + 8000))
        self.assertEqual(self.spans(), [(10, 700, True)])

    def test_noise_is_no_ride(self):
        rnd = random.Random(1)
        # Indoors the chip reports speeds it does not believe in itself; short twitches; cranks turned on a stand.
        noise = [(s, "gps 33.300000 -116.900000 alt=1.0 acc=12.0 spd=%.2f brg=0 sacc=%.2f bacc=180" % (rnd.uniform(0, 2.5), rnd.uniform(3, 20)))
                 for s in range(0, 900)]
        self.log("100000", noise + riding(1000, 1006) + [(s, "nofix pwr=90 cad=60") for s in range(2000, 2100)])
        self.assertEqual(self.spans(), [])

    def test_a_simulation_is_left_out(self):
        self.log("100000", [(1, "SIMULATION at 5.0 m/s along 'x' (not a ride)")] + riding(10, 700))
        logs, rides = ridelog.load(self.raw)
        self.assertEqual((len(rides), len(logs.simulated)), (0, 1))

    def test_damaged_lines_are_skipped(self):
        path = self.log("100000", riding(10, 700))
        with open(path, "ab") as f:
            f.write(b"\xff\xfe\x00\n1750000 gps\n%d gps 1 2 alt=x\n%d power 2a63 zz\n%d hr 2a37" % (T0, T0, T0))
        self.assertEqual([s[:2] for s in self.spans()], [(10, 700)])


class Numbers(Folder):
    def test_totals_of_a_steady_ride(self):
        # 1000 s at 5 m/s, 100 and 300 W in turns of two minutes.
        self.log("100000", riding(10, 1010, start_m=3700, watts=lambda s: 300 if s // 120 % 2 else 100))
        r = self.rides()[0]
        t = r.totals()
        self.assertAlmostEqual(t["distance_m"], 5000, delta=10)
        self.assertEqual((t["duration_s"], t["moving_s"], round(t["avg_hr"])), (1000, 1001, 140))
        watts = [300 if s // 120 % 2 else 100 for s in range(10, 1011)]
        self.assertAlmostEqual(t["avg_power_w"], sum(watts) / len(watts), delta=3)
        thirty = [sum(watts[i:i + 30]) / 30 for i in range(len(watts) - 29)]
        self.assertAlmostEqual(t["np_w"], (sum(w ** 4 for w in thirty) / len(thirty)) ** 0.25, delta=3)
        self.assertAlmostEqual(t["ascent_m"], at(8700)[2] - at(3700)[2], delta=6)
        self.assertEqual({s.cadence for s in r.samples()[5:]}, {60})

    def test_height_from_the_gps_or_the_route(self):
        self.log("100000", riding(10, 700))
        self.assertAlmostEqual(self.rides()[0].samples()[300].alt, at(1450 + 50)[2], delta=2)
        self.assertAlmostEqual(self.rides(sea=-47)[0].samples()[300].alt, at(1500)[2] - 47, delta=2)
        self.log("100000", riding(10, 700) + [(40, "altitude calibrated to route %.1f" % (at(150)[2] + 100))])
        self.assertAlmostEqual(self.rides(sea=-47)[0].samples()[300].alt, at(1500)[2] + 100, delta=2)

    def test_seconds_without_a_fix_are_ridden_but_have_no_place(self):
        tunnel = [(s, "nofix pwr=200 cad=60") for s in range(301, 361)]
        self.log("100000", riding(10, 300) + tunnel + riding(361, 700, start_m=1800))
        r = self.rides()[0]
        self.assertEqual(self.spans(), [(10, 700, False)])
        gone = [s for s in r.samples() if s.lat is None]
        self.assertTrue(50 <= len(gone) <= 60 and all(s.moving for s in gone), len(gone))
        self.assertEqual(r.totals()["moving_s"], 691)

    def test_a_ride_on_the_trainer(self):
        lines = standing(0, 900) + [(5, "indoor on")] + [(s, "trainer pwr=180 cad=85 spd=8.00 st=3 fl=0 tgt=180") for s in range(10, 800)]
        self.log("100000", lines)
        r = self.rides()[0]
        t = r.totals()
        self.assertTrue(r.indoor)
        self.assertEqual((self.spans(), round(t["distance_m"]), round(t["avg_power_w"]), t["ascent_m"]), ([(10, 799, False)], 790 * 8, 180, 0))
        self.assertNotIn("Position", tcx.build(r))

    def test_ant_power(self):
        self.log("100000", [(s, b) for s, b in riding(10, 700) if not b.startswith("power")]
                 + [(s + 0.2, "power ant pwr=210 cad=88 dev=12345 page=10ff") for s in range(10, 701)])
        self.assertEqual((round(self.rides()[0].totals()["avg_power_w"]), self.rides()[0].samples()[50].cadence), (210, 88))

    def test_the_tcx_holds_what_the_samples_hold(self):
        self.log("100000", riding(10, 700))
        r = self.rides()[0]
        ns = {"t": tcx.TCX, "e": tcx.EXT}
        root = ET.fromstring(tcx.build(r))
        points = root.findall(".//t:Trackpoint", ns)
        self.assertEqual(len(points), 691)
        p, s = points[100], r.samples()[100]
        self.assertEqual(p.find("t:Time", ns).text, "2025-06-15T15:08:30.000Z")
        self.assertAlmostEqual(float(p.find("t:Position/t:LatitudeDegrees", ns).text), at(500)[0], places=5)
        self.assertAlmostEqual(float(p.find("t:Position/t:LongitudeDegrees", ns).text), at(500)[1], places=5)
        self.assertAlmostEqual(float(p.find("t:AltitudeMeters", ns).text), s.alt, places=1)
        self.assertEqual([p.find(x, ns).text for x in ("t:HeartRateBpm/t:Value", "t:Cadence", "t:Extensions/e:TPX/e:Watts")], ["140", "60", "200"])
        self.assertTrue(math.isclose(float(root.find(".//t:Lap/t:DistanceMeters", ns).text), 3450, abs_tol=6))


# ---- the Karoo ----

FAKE_ADB = '''
import os, shutil, sys
device = os.environ["FAKE_KAROO"]
if sys.argv[1] == "ls":
    print("000041f8 00001000 65000000 .")
    for n in sorted(os.listdir(device)):
        print("000081b0 %08x 65000000 %s" % (os.path.getsize(os.path.join(device, n)), n))
elif os.environ.get("FAKE_CUT") == os.path.basename(sys.argv[2]):
    sys.stderr.write("adb: error: device offline"); sys.exit(1)
else:
    shutil.copyfile(os.path.join(device, os.path.basename(sys.argv[2])), sys.argv[3])
'''


class Pull(Folder):
    def setUp(self):
        super().setUp()
        self.device = os.path.join(self.dir, "karoo")
        os.mkdir(self.device)
        script = os.path.join(self.dir, "adb.py")
        with open(script, "w") as f:
            f.write(FAKE_ADB)
        self.adb = ride.Adb(sys.executable)
        self.adb.command.append(script)
        os.environ["FAKE_KAROO"] = self.device
        self.addCleanup(os.environ.pop, "FAKE_KAROO")
        self.addCleanup(os.environ.pop, "FAKE_CUT", None)

    def put(self, name, data, where=None):
        with open(os.path.join(where or self.device, name), "wb") as f:
            f.write(data)

    def here(self):
        out = {}
        for n in os.listdir(self.raw):
            with open(os.path.join(self.raw, n), "rb") as f:
                out[n] = f.read()
        return out

    def test_new_and_grown_logs_and_nothing_else(self):
        a, b = "ride-20250615-100000.log", "ride-20250616-100000.log"
        self.put(a, b"1 a\n"); self.put(b, b"2 b\n"); self.put("evil name.log", b"x"); self.put("other.txt", b"x")
        self.assertEqual(ride.pull(self.adb, self.raw), (2, 0, []))
        self.put(b, b"2 b\n3 c\n")
        self.assertEqual(ride.pull(self.adb, self.raw), (0, 1, []))
        self.assertEqual(ride.pull(self.adb, self.raw), (0, 0, []))
        self.assertEqual(self.here(), {a: b"1 a\n", b: b"2 b\n3 c\n"})

    def test_a_copy_is_never_shortened_or_overwritten(self):
        a, b = "ride-20250615-100000.log", "ride-20250616-100000.log"
        self.put(a, b"1 a\n", self.raw); self.put(b, b"long copy\n", self.raw)
        self.put(a, b"9 zzzzzz\n"); self.put(b, b"long\n")
        self.assertEqual(ride.pull(self.adb, self.raw), (0, 0, [a]))
        self.assertEqual(self.here(), {a: b"1 a\n", b: b"long copy\n"})

    def test_a_cable_pulled_out_changes_nothing(self):
        a, b = "ride-20250615-100000.log", "ride-20250616-100000.log"
        self.put(a, b"1 a\n"); self.put(b, b"2 b\n")
        os.environ["FAKE_CUT"] = b
        with self.assertRaisesRegex(strava.Problem, "No Karoo found"):
            ride.pull(self.adb, self.raw)
        self.assertEqual([n for n in self.here() if ridelog.NAME_RE.match(n)], [])


# ---- Strava ----

class FakeStrava(http.server.ThreadingHTTPServer):
    """Answers from a script: {"POST /api/v3/uploads": [(status, body), ...]}, the last one repeating. The body "drop"
    closes the connection without an answer."""

    def __init__(self):
        super().__init__(("127.0.0.1", 0), Answer)
        self.script, self.seen = {}, []
        threading.Thread(target=self.serve_forever, args=(0.02,), daemon=True).start()

    site = property(lambda self: "http://127.0.0.1:%d" % self.server_port)

    def count(self, route):
        return sum(1 for r, _, _ in self.seen if r == route)


class Answer(http.server.BaseHTTPRequestHandler):
    def handle_any(self):
        route = "%s %s" % (self.command, self.path)
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        self.server.seen.append((route, self.headers.get("Authorization"), body))
        script = self.server.script.get(route) or [(404, {"message": "not scripted"})]
        status, answer = script.pop(0) if len(script) > 1 else script[0]
        if answer == "drop":
            self.close_connection = True
            return
        data = json.dumps(answer).encode()
        self.send_response(status)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_GET = do_POST = handle_any

    def log_message(self, *args):
        pass


UPLOADS, RESULT, TOKEN = "POST /api/v3/uploads", "GET /api/v3/uploads/7", "POST /oauth/token"
BUSY = {"id": 7, "status": "Your activity is still being processed.", "error": None, "activity_id": None}
READY = {"id": 7, "status": "Your activity is ready.", "error": None, "activity_id": 99}
NEW_TOKENS = {"access_token": "ACCESS-2", "refresh_token": "REFRESH-2", "expires_at": 4102444800}


class Upload(Folder):
    def setUp(self):
        super().setUp()
        self.server = FakeStrava()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        self.home = os.path.join(self.dir, "home")
        self.client = strava.Strava(self.home, self.server.site, sleep=lambda s: None)
        self.tokens()
        self.log("100000", riding(10, 700) + [(720, "ride end (button) dist=1 moving=1 ascent=0 descent=0")])
        self.name = self.rides()[0].id

    def tokens(self, **change):
        strava.save_json(self.client.token_path, dict({"client_id": "42", "client_secret": "SECRET", "access_token": "ACCESS-1",
                                                       "refresh_token": "REFRESH-1", "expires_at": 4102444800}, **change))

    def run_(self, *argv):
        """(exit status, what was printed) of a command, checking that no secret is ever among it."""
        said = []
        status = ride.main(["--rides", os.path.join(self.dir, "rides")] + list(argv), self.client, said.append)
        text = "\n".join(said)
        for secret in ("ACCESS", "REFRESH", "SECRET"):
            self.assertNotIn(secret, text)
        return status, text

    def state(self):
        return {k: v["state"] for k, v in strava.Uploads(self.home).all().items()}

    def test_one_ride_once(self):
        self.server.script = {UPLOADS: [(201, BUSY)], RESULT: [(200, BUSY), (200, READY)]}
        status, said = self.run_("upload", "last", "--sport", "GravelRide")
        self.assertEqual((status, said), (0, "%s is on Strava: %s/activities/99" % (self.name, strava.SITE)))
        (_, auth, body), = [s for s in self.server.seen if s[0] == UPLOADS]
        self.assertEqual(auth, "Bearer ACCESS-1")
        for piece in (b'name="data_type"\r\n\r\ntcx\r\n', b'name="external_id"\r\n\r\nkaroo-' + self.name.encode() + b"\r\n",
                      b'name="sport_type"\r\n\r\nGravelRide\r\n', b"<TrainingCenterDatabase"):
            self.assertIn(piece, body)
        for again in ("last", "1", self.name):
            self.assertEqual(self.run_("upload", again)[0], 1)
        self.assertEqual(self.server.count(UPLOADS), 1)
        self.assertIn("uploaded", self.run_("list")[1])

    def test_the_note_is_there_before_the_request(self):
        seen = []
        real = self.client._request
        self.client._request = lambda method, path, *a, **k: (seen.append((path, self.state())), real(method, path, *a, **k))[1]
        self.server.script = {UPLOADS: [(201, READY)]}
        self.run_("upload", "1")
        self.assertEqual(seen, [("/api/v3/uploads", {self.name: "sending"})])

    def test_a_crash_while_sending_is_not_followed_by_a_second_request(self):
        def crash(*a, **k):
            raise KeyboardInterrupt
        self.client._request = crash
        with self.assertRaises(KeyboardInterrupt):
            self.run_("upload", "1")
        client = strava.Strava(self.home, self.server.site)
        status, said = ride.main(["--rides", os.path.join(self.dir, "rides"), "upload", "1"], client, lambda s: None), self.state()
        self.assertEqual((status, said, self.server.seen), (1, {self.name: "sending"}, []))

    def test_a_lost_answer_is_reported_and_not_retried(self):
        for answer in ((0, "drop"), (502, {})):
            with self.subTest(answer=answer):
                self.server.seen.clear()
                self.server.script = {UPLOADS: [answer]}
                status, said = self.run_("upload", "1")
                self.assertEqual((status, self.state()), (1, {self.name: "unknown"}))
                self.assertIn("may or may not", said)
                self.run_("upload", "1")
                self.assertEqual(self.server.count(UPLOADS), 1)
                self.run_("settle", self.name, "not-there")
                self.assertEqual(self.state(), {})
        self.server.script = {UPLOADS: [(201, READY)]}
        self.assertEqual(self.run_("upload", "1")[0], 0)

    def test_settled_as_there_stays_unsent(self):
        self.server.script = {UPLOADS: [(0, "drop")]}
        self.run_("upload", "1")
        self.assertEqual(self.run_("settle", "1", "there")[0], 0)
        self.assertEqual(self.run_("upload", "1")[0], 1)
        self.assertEqual(self.server.count(UPLOADS), 1)

    def test_no_connection_leaves_no_note(self):
        client = strava.Strava(self.home, "http://127.0.0.1:1")
        ok, said = client.upload(self.rides()[0], b"x", "Ride", strava.Uploads(self.home))
        self.assertEqual((ok, self.state()), (False, {}))
        self.assertIn("Not sent", said)

    def test_still_processing_is_asked_again_later(self):
        self.server.script = {UPLOADS: [(201, BUSY)], RESULT: [(200, BUSY)]}
        self.assertEqual(self.run_("upload", "1")[0], 1)
        self.assertEqual((self.state(), self.server.count(RESULT)), ({self.name: "processing"}, len(strava.POLL_WAITS_S)))
        self.server.script[RESULT] = [(200, READY)]
        self.assertEqual(self.run_("check", "1")[0], 0)
        self.assertEqual((self.state(), self.server.count(UPLOADS)), ({self.name: "uploaded"}, 1))

    def test_refusals_create_nothing_and_duplicates_are_kept(self):
        self.server.script = {UPLOADS: [(400, {"message": "Bad Request"}), (429, {}), (201, BUSY)],
                              RESULT: [(200, dict(BUSY, error="x.tcx duplicate of activity 5", status="There was an error processing your activity."))]}
        self.assertIn("Bad Request", self.run_("upload", "1")[1])
        self.assertIn("wait 15 minutes", self.run_("upload", "1")[1])
        self.assertEqual(self.state(), {})
        self.assertIn("duplicate of activity 5", self.run_("upload", "1")[1])
        self.assertEqual(self.state(), {self.name: "duplicate"})

    def test_an_old_token_is_renewed_and_saved(self):
        self.tokens(expires_at=int(time.time()) - 5)
        self.server.script = {TOKEN: [(200, NEW_TOKENS)], UPLOADS: [(201, READY)]}
        self.assertEqual(self.run_("upload", "1")[0], 0)
        kept = strava.load_json(self.client.token_path)
        self.assertEqual((kept["access_token"], kept["refresh_token"], kept["client_id"]), ("ACCESS-2", "REFRESH-2", "42"))
        self.assertEqual([r for r, _, _ in self.server.seen], [TOKEN, UPLOADS])

    def test_a_refused_token_is_renewed_once(self):
        self.server.script = {TOKEN: [(200, NEW_TOKENS)], UPLOADS: [(401, {}), (201, READY)]}
        self.assertEqual(self.run_("upload", "1")[0], 0)
        self.assertEqual([a for r, a, _ in self.server.seen if r == UPLOADS], ["Bearer ACCESS-1", "Bearer ACCESS-2"])
        self.run_("settle", "1", "not-there")
        self.server.seen.clear()
        self.server.script = {TOKEN: [(200, NEW_TOKENS)], UPLOADS: [(401, {})]}
        self.assertIn("ride.py auth", self.run_("upload", "1")[1])
        self.assertEqual((self.server.count(UPLOADS), self.state()), (2, {}))

    def test_a_ride_that_may_go_on_is_not_sent(self):
        self.log("100000", riding(10, 700))
        self.assertIn("may not be over", self.run_("upload", "1")[1])
        self.assertEqual(self.server.seen, [])

    def test_a_ride_that_overlaps_a_sent_one_is_not_sent(self):
        self.server.script = {UPLOADS: [(201, READY)]}
        self.run_("upload", "1")
        self.log("095900", riding(0, 9, speed=5.0))          # an older log turns up: the ride now starts earlier
        self.assertNotEqual(self.rides()[0].id, self.name)
        self.assertEqual(self.run_("upload", "1")[0], 1)
        self.assertEqual(self.server.count(UPLOADS), 1)

    def test_a_damaged_list_stops_everything(self):
        with open(strava.Uploads(self.home).path, "w") as f:
            f.write("{")
        self.assertIn("Nothing was sent", self.run_("upload", "1")[1])
        self.assertEqual(self.server.seen, [])

    def test_two_at_once(self):
        with strava.locked(self.home):
            self.assertIn("Another upload is running", self.run_("upload", "1")[1])
        self.assertEqual(self.server.seen, [])

    @unittest.skipIf(os.name == "nt", "Windows has no file modes")
    def test_the_token_file_is_for_its_owner_only(self):
        self.assertEqual(stat.S_IMODE(os.stat(self.client.token_path).st_mode), 0o600)

    def test_connecting(self):
        os.remove(self.client.token_path)
        self.assertIn("ride.py auth", self.run_("upload", "1")[1])
        self.server.script = {TOKEN: [(200, NEW_TOKENS)]}
        said = []

        def browser(url, scope="read,activity:write", state=None):
            q = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
            back = q["redirect_uri"][0].replace("localhost", "127.0.0.1") + "?" + urllib.parse.urlencode(
                {"state": state or q["state"][0], "code": "CODE", "scope": scope})
            threading.Thread(target=lambda: urllib.request.urlopen(back).read(), daemon=True).start()

        secret = "s" * 40
        ride.authorise(self.client, said.append, browser, lambda _: "42", lambda _: secret)
        self.assertEqual(strava.load_json(self.client.token_path)["refresh_token"], "REFRESH-2")
        form = urllib.parse.parse_qs(self.server.seen[-1][2].decode())
        self.assertEqual((form["code"], form["grant_type"]), (["CODE"], ["authorization_code"]))
        self.assertFalse([s for s in said if secret in s or "REFRESH" in s])
        for wrong in ({"scope": "read"}, {"state": "another"}):
            with self.assertRaises(strava.Problem):
                ride.authorise(self.client, said.append, lambda url: browser(url, **wrong), lambda _: "42", lambda _: secret)

    def test_tokens_go_to_strava_only(self):
        with self.assertRaises(ValueError):
            strava.Strava(self.home, "http://example.com")


class Commands(Folder):
    def test_tcx_and_list(self):
        self.log("100000", riding(10, 700) + [(720, "ride end (button) dist=1 moving=1 ascent=0 descent=0")])
        out = io.StringIO()
        client = strava.Strava(os.path.join(self.dir, "home"))
        with contextlib.redirect_stdout(out):
            self.assertEqual(ride.main(["--rides", os.path.join(self.dir, "rides"), "tcx"], client), 0)
            self.assertEqual(ride.main(["--rides", os.path.join(self.dir, "rides"), "list"], client), 0)
            self.assertEqual(ride.main(["--rides", os.path.join(self.dir, "rides"), "tcx", "9"], client), 1)
        self.assertEqual(len(os.listdir(os.path.join(self.dir, "rides", "tcx"))), 1)
        self.assertIn("3.4 km", out.getvalue().replace("3.5 km", "3.4 km"))
        self.assertIn("There is no ride \"9\"", out.getvalue())


if __name__ == "__main__":
    unittest.main()
