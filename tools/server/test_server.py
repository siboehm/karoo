"""`python3 -m unittest` in this directory. Needs openssl, no network: the keys are made here for each run, and the bucket is
one in memory or a pretend B2 on this computer."""
import datetime
import hashlib
import http.server
import json
import os
import sys
import tempfile
import threading
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import b2                             # noqa: E402
import fetch                          # noqa: E402
import ota                            # noqa: E402
import publish                        # noqa: E402
import server                         # noqa: E402
import wire                           # noqa: E402
from strava import Problem            # noqa: E402

LOG = "ride-20300601-080000.log"
TEXT = b"".join(b"%d gps 10.000000 -30.000000 alt=20.0 acc=3.0 spd=5.00\n" % (1906531200000 + 1000 * i) for i in range(400))
NOW = 1906540000.0                    # an invented time in 2030, the day of the log


class Memory:
    """A bucket that keeps every version, as B2 does."""

    def __init__(self):
        self.versions, self.n, self.fail_delete = [], 0, False

    def _add(self, name, data, hide=False):
        self.n += 1
        self.versions.append({"name": name, "id": "v%d" % self.n, "data": data, "hide": hide})
        return "v%d" % self.n

    def upload(self, name, data):
        return self._add(name, data)

    def hide(self, name):
        return self._add(name, b"", True)

    def list(self, prefix, limit):
        return [{"name": v["name"], "id": v["id"], "size": len(v["data"]), "uploaded_ms": 0, "hide": v["hide"]}
                for v in reversed(self.versions) if v["name"].startswith(prefix)][:limit]

    def download(self, file_id, limit):
        for v in self.versions:
            if v["id"] == file_id:
                return v["data"]
        raise b2.B2Error(404, "not_found")

    def delete(self, name, file_id):
        if self.fail_delete:
            raise b2.B2Error(503, "busy")
        self.versions = [v for v in self.versions if v["id"] != file_id]

    def current(self, name):
        """What the Karoo gets when it downloads by name."""
        newest = next((v for v in reversed(self.versions) if v["name"] == name), None)
        return None if newest is None or newest["hide"] else newest["data"]


class Case(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.pem = {}
        for who in ("server", "device", "stranger"):
            private, public = (os.path.join(tmp.name, "%s_%s.pem" % (who, half)) for half in ("private", "public"))
            server.make_key(private)
            wire.openssl(["pkey", "-in", private, "-pubout", "-out", public])
            cls.pem[who] = (private, public)

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir, self.bucket = tmp.name, Memory()
        self.logs = os.path.join(tmp.name, "rides", "raw")

    def chunk(self, start, end, log=LOG, text=TEXT, name=None, **lie):
        self.bucket.upload(name or "in/%s/%012d-%012d" % (log, start, end), wire.seal(log, start, text[start:end], self.pem["server"][1], **lie))

    def fetch(self):
        return fetch.fetch(self.bucket, self.logs, self.pem["server"][0])

    def log(self, log=LOG):
        with open(os.path.join(self.logs, log), "rb") as f:
            return f.read()

    def write(self, path, data):
        path = os.path.join(self.dir, path)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "wb") as f:
            f.write(data if isinstance(data, bytes) else json.dumps(data).encode())
        return path

    def karoo(self, bucket=None):
        """({role: content}, manifest) as the Karoo would take them in."""
        role, manifest = wire.open_out((bucket or self.bucket).current("out/manifest"), self.pem["device"][0], self.pem["server"][1])
        self.assertEqual(role, "manifest")
        manifest, got = json.loads(manifest), {}
        for o in manifest["objects"]:
            blob = self.bucket.current(o["object"])
            self.assertEqual((hashlib.sha256(blob).hexdigest(), len(blob)), (o["sha256"], o["size"]))
            self.assertRegex(o["object"], r"^out/c/[0-9a-f]{40}$")
            self.assertRegex(o["name"], r"^[a-z0-9_./-]{1,64}$")
            role, content = wire.open_out(blob, self.pem["device"][0], self.pem["server"][1])
            self.assertEqual(role, o["name"])
            got[role] = content
        return got, manifest


class Wire(Case):
    def test_a_chunk_opens_to_what_went_in(self):
        blob = wire.seal(LOG, 100, TEXT[100:5000], self.pem["server"][1])
        self.assertEqual(wire.open_chunk(blob, self.pem["server"][0]), (LOG, 100, 5000, TEXT[100:5000]))
        # the layout of README.md, byte by byte, so that a change here cannot pass unseen
        n = len(LOG)
        self.assertEqual(blob[:6 + n], b"KDRP\x01" + bytes([n]) + LOG.encode())
        self.assertEqual([int.from_bytes(blob[a + n:b + n], "big") for a, b in ((6, 14), (14, 22), (22, 24))], [100, 5000, 384])
        self.assertEqual((len(blob) - (24 + n + 384 + 16) - 32) % 16, 0)

    def test_every_damaged_chunk_is_refused(self):
        blob = wire.seal(LOG, 0, TEXT[:500], self.pem["server"][1])
        for at in (0, 4, 5, 8, 35, 45, 60, 300, len(blob) - 40, len(blob) - 1):
            bad = bytearray(blob)
            bad[at] ^= 1
            with self.assertRaises(wire.BadObject):
                wire.open_chunk(bytes(bad), self.pem["server"][0])
        for cut in (b"", blob[:3], blob[:40], blob[:-1], blob + b"x"):
            with self.assertRaises(wire.BadObject):
                wire.open_chunk(cut, self.pem["server"][0])
        with self.assertRaises(wire.BadObject) as e:
            wire.open_chunk(blob, self.pem["stranger"][0])
        self.assertEqual(e.exception.reason, "bad_key")

    def test_a_chunk_that_unpacks_to_more_than_it_says(self):
        with self.assertRaises(wire.BadObject) as e:
            wire.open_chunk(wire.seal(LOG, 0, b"\0" * 1_000_000, self.pem["server"][1], end=100), self.pem["server"][0])
        self.assertEqual(e.exception.reason, "bad_length")

    def test_an_object_for_the_karoo(self):
        blob = wire.seal_out("routes.json", TEXT, self.pem["device"][1], self.pem["server"][0])
        self.assertEqual(wire.open_out(blob, self.pem["device"][0], self.pem["server"][1]), ("routes.json", TEXT))
        self.assertEqual(blob[:17], b"KDRO\x01\x0broutes.json")
        self.assertEqual((int.from_bytes(blob[17:25], "big"), int.from_bytes(blob[25:27], "big")), (len(TEXT), 384))
        self.assertEqual(int.from_bytes(blob[-386:-384], "big"), 384)
        forged = wire.seal_out("routes.json", TEXT, self.pem["device"][1], self.pem["stranger"][0])
        with self.assertRaises(wire.BadObject) as e:
            wire.open_out(forged, self.pem["device"][0], self.pem["server"][1])
        self.assertEqual(e.exception.reason, "bad_signature")


class Fetch(Case):
    def test_pieces_become_the_log_and_leave_the_bucket(self):
        self.chunk(9000, len(TEXT)); self.chunk(0, 4000); self.chunk(4000, 9000)
        got = self.fetch()
        self.assertEqual((got["appended"], got["logs"], got["problems"]), (len(TEXT), [LOG], {}))
        self.assertEqual(self.log(), TEXT)
        self.assertEqual(self.bucket.versions, [])

    def test_sent_twice_or_cut_differently(self):
        self.chunk(0, 4000); self.fetch()
        self.chunk(0, 4000); self.chunk(0, 6000); self.chunk(5000, 7000)
        got = self.fetch()
        self.assertEqual((got["appended"], got["problems"], self.log(), self.bucket.versions), (3000, {}, TEXT[:7000], []))

    def test_a_gap_waits_and_the_cable_closes_it(self):
        self.chunk(4000, 9000)
        self.assertEqual(self.fetch()["problems"], {"gap": [LOG]})
        self.assertFalse(os.path.exists(os.path.join(self.logs, LOG)))
        self.write("rides/raw/" + LOG, TEXT[:5000])            # tools/ride/ride.py pull puts it here
        self.assertEqual(self.fetch()["problems"], {})
        self.assertEqual(self.log(), TEXT[:9000])

    def test_what_does_not_fit_stays_and_changes_nothing(self):
        self.write("rides/raw/" + LOG, TEXT[:1000])
        self.chunk(0, 1000, text=TEXT.replace(b"spd=5", b"spd=6"))
        self.chunk(0, 500, name="in/%s/%012d-%012d" % (LOG, 1000, 1500))
        self.chunk(0, 500, name="in/../../etc/passwd/000000000000-000000000500")
        self.bucket.upload("in/%s/%012d-%012d" % (LOG, 0, 1001), b"nonsense")
        self.assertEqual(set(self.fetch()["problems"]), {"different_content", "header_mismatch", "unexpected_object", "not_a_chunk"})
        self.assertEqual((self.log(), len(self.bucket.versions)), (TEXT[:1000], 4))

    def test_a_link_in_the_place_of_a_log(self):
        target = self.write("elsewhere", b"")
        os.makedirs(self.logs)
        os.symlink(target, os.path.join(self.logs, LOG))
        self.chunk(0, 1000)
        self.assertEqual(self.fetch()["problems"], {"not_a_plain_file": [LOG]})
        self.assertEqual(os.path.getsize(target), 0)

    def test_a_delete_that_fails_is_made_up_for(self):
        self.chunk(0, 1000)
        self.bucket.fail_delete = True
        self.assertEqual(list(self.fetch()["problems"]), ["delete_failed"])
        self.bucket.fail_delete = False
        self.assertEqual((self.fetch()["appended"], self.bucket.versions, self.log()), (0, [], TEXT[:1000]))


ROUTE = {"name": "Über the hill", "points": [[10.0, -30.0, 5.0, 0.0], [10.001, -30.0, 12.0, 110.5], [10.002, -30.0, 11.0, 221.0]], "cues": [[1, "L", "Some Road"]]}


class Whole(Case):
    """`run`, with the bucket looked at as the Karoo does."""

    def setUp(self):
        super().setUp()
        pairs = {k: {"id": k, "key": "secret-" + k} for k in ("server_key", "device_key", "device_read_key")}
        path = self.write("home/config.json", dict(pairs, bucket="b", ftp=250, **{k: os.path.join(self.dir, k) for k in ("rides", "routes", "workouts")}))
        os.chmod(path, 0o600)
        self.c = server.Config(os.path.join(self.dir, "home"))
        self.c.server_private, self.c.server_public = self.pem["server"]
        self.c.device_public = self.pem["device"][1]
        self.write("routes/Sunday Loop.json", ROUTE)

    def run_(self, now=NOW):
        self.said = []
        return server.run(self.c, self.bucket, now, self.said.append)

    def test_everything_reaches_the_karoo(self):
        self.chunk(0, 5000)
        steps = [{"type": "work", "s": 600, "lo": 0.9, "hi": 1.0}]
        for i, day in enumerate(("2030-05-01", "2030-06-02", "2030-06-01")):
            self.write("workouts/w%d.json" % i, {"schema": 1, "id": "w%d" % i, "name": "W", "planned_date": day, "steps": steps})
        self.assertTrue(self.run_(), self.said)
        got, manifest = self.karoo()
        self.assertEqual(set(got), {"routes.json", "route/sunday-loop.json", "workout/w1.json", "workout/w2.json", "settings.json", "ack.json"})
        row, = json.loads(got["routes.json"])["routes"]
        self.assertEqual({k: row[k] for k in ("id", "name", "distance_m", "climb_m", "start", "cues", "starred", "time_s")},
                         {"id": "sunday-loop", "name": "Über the hill", "distance_m": 221, "climb_m": 7, "start": [10.0, -30.0], "cues": 1, "starred": False, "time_s": None})
        route = json.loads(got["route/sunday-loop.json"])
        self.assertEqual((route["points"], route["cues"]), (ROUTE["points"], ROUTE["cues"]))
        self.assertEqual(json.loads(got["settings.json"]), {"ftp": 250})
        self.assertEqual(json.loads(got["ack.json"]), {"logs": {LOG: 5000}})          # what arrived in this very pass
        self.assertEqual([(w["id"], w["file"], w["duration_s"]) for w in manifest["workouts"]], [("w2", "workout/w2.json", 600), ("w1", "workout/w1.json", 600)])
        self.assertEqual((manifest["format"], manifest["seq"], manifest["time_ms"]), (1, int(NOW * 1000), int(NOW * 1000)))

    def test_nothing_new_is_not_sent_again_and_old_things_go(self):
        self.run_()
        first = [v["id"] for v in self.bucket.versions]
        self.run_(NOW + 300)
        self.assertEqual([v["id"] for v in self.bucket.versions], first)
        os.remove(os.path.join(self.c.routes, "Sunday Loop.json"))
        self.run_(NOW + 600)
        got, manifest = self.karoo()
        self.assertEqual((set(got), manifest["seq"]), ({"routes.json", "settings.json", "ack.json"}, int((NOW + 600) * 1000)))
        self.assertEqual(len(self.bucket.versions), 4)
        os.remove(self.c.published)                                                    # the state is lost; the clock still makes it newer
        self.run_(NOW + 900)
        self.assertGreater(self.karoo()[1]["seq"], manifest["seq"])

    def test_a_stranger_with_the_karoos_key(self):
        self.run_()
        self.bucket.hide("out/manifest")
        self.bucket.upload("out/manifest", b"mine")
        self.bucket.upload("out/c/" + "0" * 40, b"mine")
        self.run_(NOW + 300)
        self.assertEqual(len(self.karoo()[0]), 4)
        self.assertEqual(len(self.bucket.versions), 5)

    def test_a_new_key_on_the_karoo(self):
        self.run_()
        self.c.device_public, self.pem_before = self.pem["stranger"][1], self.pem["device"]
        self.run_(NOW + 300)
        role, _ = wire.open_out(self.bucket.current("out/manifest"), self.pem["stranger"][0], self.pem["server"][1])
        self.assertEqual((role, len(self.bucket.versions)), ("manifest", 5))

    def test_files_that_cannot_be_used_are_named_and_hold_nothing_up(self):
        self.write("routes/broken.json", b"{")
        self.write("routes/flat.json", {"points": [[1, 2]]})
        self.write("workouts/undated.json", {"schema": 1, "id": "x", "steps": []})
        self.assertFalse(self.run_())
        self.assertEqual(len(self.karoo()[0]), 4)
        with open(self.c.last) as f:
            self.assertEqual([os.path.basename(p) for p in json.load(f)["problems"]["not_sent"]], ["broken.json", "flat.json", "undated.json"])

    def test_without_the_karoos_key_logs_still_arrive(self):
        self.c.device_public = os.path.join(self.dir, "none")
        self.chunk(0, 1000)
        self.assertFalse(self.run_())
        self.assertEqual(self.log(), TEXT[:1000])
        self.assertIn("no_device_key", self.said[0])

    def test_an_app_update(self):
        apk, facts = self.write("a.apk", b"PK" * 5000), ("dev.karooride", 7, "c" * 64)
        ota.offer(apk, "0123abcdef", self.c.ota, facts)
        self.run_()
        got, _ = self.karoo()
        self.assertEqual(got["app.apk"], b"PK" * 5000)
        self.assertEqual(json.loads(got["app.json"]), {"version_code": 7, "commit": "0123abcdef", "sha256": hashlib.sha256(b"PK" * 5000).hexdigest(), "size": 10000})
        self.assertTrue(ota.withdraw(self.c.ota))
        self.assertFalse(ota.withdraw(self.c.ota))
        self.run_(NOW + 300)
        self.assertNotIn("app.apk", self.karoo()[0])
        for wrong in (("dev.karooride", 7, "c" * 64), ("com.example", 8, "c" * 64), ("dev.karooride", 8, "d" * 64)):
            with self.assertRaises(ota.Refused):
                ota.offer(apk, "0123abcdef", self.c.ota, wrong)
        with self.assertRaises(ota.Refused):
            ota.offer(apk, "", self.c.ota, ("dev.karooride", 8, "c" * 64))
        ota.offer(apk, "0123abcdef", self.c.ota, ("dev.karooride", 8, "c" * 64))
        self.write("home/ota/app.apk", b"other")                                       # not the file that was offered
        self.assertEqual(ota.content(self.c.ota), {})

    def test_a_configuration_others_can_read_is_refused(self):
        os.chmod(os.path.join(self.c.home, "config.json"), 0o644)
        with self.assertRaises(Problem):
            server.Config(self.c.home)


class Setup(Case):
    class Karoo:
        """adb, with a folder for the Karoo."""

        def __init__(self, key):
            self.files, self.key = {}, key

        def run(self, what, source, target):
            if what == "push":
                with open(source) as f:
                    self.files[target] = f.read()
            elif self.key is None:
                raise Problem("no such file")
            else:
                with open(self.key) as f, open(target, "w") as g:
                    g.write(f.read())

    def test_setup(self):
        keys = {k: {"id": k + "-id", "key": k + "-secret"} for k in ("server_key", "device_key", "device_read_key")}
        os.chmod(self.write("config.json", dict(keys, bucket="b", rides=self.dir)), 0o600)
        c, said = server.Config(self.dir), []
        karoo = self.Karoo(None)
        self.assertFalse(server.setup(c, karoo, said.append))
        karoo.key = self.pem["device"][1]
        self.assertTrue(server.setup(c, karoo, said.append))
        self.assertEqual(os.stat(c.server_private).st_mode & 0o777, 0o600)
        (name, text), = karoo.files.items()
        self.assertEqual(name, "/sdcard/Android/data/dev.karooride/files/drop.json")
        with open(c.server_public) as f:
            self.assertEqual(json.loads(text), {"format": 1, "bucket": "b", "authorizeUrl": b2.AUTHORIZE_URL, "keyId": "device_key-id", "applicationKey": "device_key-secret",
                                                "readKeyId": "device_read_key-id", "readApplicationKey": "device_read_key-secret", "publicKey": f.read()})
        self.assertNotIn("secret", text.replace("device_key-secret", "").replace("device_read_key-secret", "") + " ".join(said))      # never the server's own key
        blob = wire.seal(LOG, 0, TEXT[:100], c.server_public)
        self.assertEqual(wire.open_chunk(blob, c.server_private)[3], TEXT[:100])


class Backblaze(unittest.TestCase):
    """b2.py against a pretend B2 that answers as B2's documentation says."""

    def setUp(self):
        test = self
        self.memory, self.seen, self.refuse_uploads = Memory(), [], 0

        class Handler(http.server.BaseHTTPRequestHandler):
            def answer(self, status, data):
                data = data if isinstance(data, bytes) else json.dumps(data).encode()
                self.send_response(status)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_GET(self):
                test.seen.append(self.headers["Authorization"])
                if self.path == "/auth":
                    return self.answer(200, {"authorizationToken": "T", "apiUrl": test.url, "downloadUrl": test.url, "allowed": {"bucketName": "mine", "bucketId": "B"}})
                try:
                    self.answer(200, test.memory.download(self.path.split("fileId=")[1], 0))
                except b2.B2Error:
                    self.answer(404, {"code": "not_found"})

            def do_POST(self):
                body = self.rfile.read(int(self.headers["Content-Length"]))
                if self.path == "/up":
                    if test.refuse_uploads:
                        test.refuse_uploads -= 1
                        return self.answer(503, {"code": "service_unavailable"})
                    test.assertEqual(hashlib.sha1(body).hexdigest(), self.headers["X-Bz-Content-Sha1"])
                    return self.answer(200, {"fileId": test.memory.upload(self.headers["X-Bz-File-Name"], body)})
                call, p = self.path.rsplit("/", 1)[1], json.loads(body)
                if call == "b2_get_upload_url":
                    return self.answer(200, {"uploadUrl": test.url + "/up", "authorizationToken": "U"})
                if call == "b2_delete_file_version":
                    test.memory.delete(p["fileName"], p["fileId"])
                    return self.answer(200, {})
                every = test.memory.list(p["prefix"], 1000)                  # pages of two
                at = next((i for i, v in enumerate(every) if v["id"] == p.get("startFileId")), 0)
                more = every[at + 2:at + 3]
                self.answer(200, {"files": [{"action": "hide" if v["hide"] else "upload", "fileName": v["name"], "fileId": v["id"], "contentLength": v["size"],
                                             "uploadTimestamp": 1} for v in every[at:at + 2]],
                                  "nextFileName": more[0]["name"] if more else None, "nextFileId": more[0]["id"] if more else None})

            def log_message(self, *args):
                pass

        web = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = "http://127.0.0.1:%d" % web.server_port
        threading.Thread(target=web.serve_forever, args=(0.02,), daemon=True).start()
        self.addCleanup(web.server_close)
        self.addCleanup(web.shutdown)

    def test_the_calls(self):
        bucket = b2.Bucket("id", "key", "mine", self.url + "/auth")
        self.refuse_uploads = 1                                                       # the second try is taken
        ids = [bucket.upload("out/%d" % i, b"data%d" % i) for i in range(5)]
        self.memory.hide("out/3")
        listed = bucket.list("out/", 100)
        self.assertEqual([(v["name"], v["hide"]) for v in listed], [("out/3", True)] + [("out/%d" % i, False) for i in (4, 3, 2, 1, 0)])
        self.assertEqual(bucket.download(ids[1], 100), b"data1")
        bucket.delete("out/1", ids[1])
        with self.assertRaises(b2.B2Error) as e:
            bucket.download(ids[1], 100)
        self.assertEqual((e.exception.status, e.exception.code), (404, "not_found"))
        with self.assertRaises(b2.B2Error):
            bucket.download(ids[2], 3)                                                # more than allowed
        self.refuse_uploads = 2
        with self.assertRaises(b2.B2Error):
            bucket.upload("out/9", b"x")
        with self.assertRaises(b2.B2Error) as e:
            b2.Bucket("id", "key", "other", self.url + "/auth")
        self.assertEqual(e.exception.code, "key_not_for_this_bucket")


if __name__ == "__main__":
    unittest.main()
