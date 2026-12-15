"""`python3 -m unittest` in this directory. An invented crossroads; no network."""
import contextlib
import io
import json
import os
import struct
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import build_map                      # noqa: E402
import build_route                    # noqa: E402
import cues                           # noqa: E402
import osm                            # noqa: E402

LAT, LON = 33.300, -116.900           # the crossroads
DEG = 0.001                           # about 110 m north, 93 m east


def way(i, name, nodes, highway="residential"):
    return {"id": i, "tags": {"highway": highway, "name": name},
            "geometry": [{"lat": LAT + n * DEG, "lon": LON + e * DEG} for n, e in nodes]}


# Main Street runs south to north through the crossroads; Hill Road leaves it there to the east; a driveway and a bend
# in Main Street come before that.
WAYS = [way(1, "Main Street", [(-10, 0), (-6, 0), (-5, 0.5), (-4, 0.5), (0, 0), (5, 0)]),
        way(2, "Hill Road", [(0, 0), (0, 5), (3, 9)]),
        way(3, "", [(-4, 0.5), (-4, -0.5)], "service")]


def gpx(points, kind="trk", ele=True):
    pt = "trkpt" if kind == "trk" else "rtept"
    body = "".join('<%s lat="%.7f" lon="%.7f">%s</%s>' % (pt, LAT + n * DEG, LON + e * DEG, "<ele>%.1f</ele>" % h if ele and h is not None else "", pt)
                   for n, e, h in points)
    inner = "<trkseg>%s</trkseg>" % body if kind == "trk" else body
    return '<?xml version="1.0"?><gpx xmlns="http://www.topografix.com/GPX/1/1"><%s><name>Loop &amp; hill</name>%s</%s></gpx>' % (kind, inner, kind)


class Build(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = tmp.name
        self.gpx = os.path.join(tmp.name, "a ride.gpx")
        cache, osm.CACHE = osm.CACHE, os.path.join(tmp.name, "cache")
        self.addCleanup(setattr, osm, "CACHE", cache)

    def run_(self, text, *args):
        with open(self.gpx, "w", encoding="utf-8") as f:
            f.write(text)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            build_route.main([self.gpx] + list(args))
        with open(os.path.join(self.dir, "a ride.json"), encoding="utf-8") as f:
            return json.load(f), out.getvalue()

    def test_a_few_far_points_become_a_line_the_app_can_follow(self):
        route, _ = self.run_(gpx([(-10, 0, 100), (0, 0, 200), (0, 5, 250)], "rte"))
        pts = route["points"]
        self.assertEqual(route["name"], "Loop & hill")
        self.assertAlmostEqual(pts[-1][3], 1112 + 465, delta=5)
        self.assertTrue(all(5 < b[3] - a[3] <= 20.1 for a, b in zip(pts, pts[1:])))
        self.assertEqual([pts[0][:3], pts[-1][:3]], [[33.29, -116.9, 100], [33.3, -116.895, 250]])
        self.assertTrue(all(len(p) == 4 for p in pts) and "cues" not in route)

    def test_close_points_are_thinned_and_missing_heights_filled(self):
        route, _ = self.run_(gpx([(n / 100, 0, 100 + n if n % 10 == 0 else None) for n in range(-1000, 1)]), "--name", "X")
        self.assertEqual(route["name"], "X")
        self.assertTrue(all(9.9 < b[3] - a[3] < 12 for a, b in zip(route["points"][:-1], route["points"][1:-1])))
        self.assertAlmostEqual(route["points"][45][2], 100 + (route["points"][45][0] - LAT) * 1e5, delta=1.5)

    def test_no_heights_at_all(self):
        route, said = self.run_(gpx([(-10, 0, None), (0, 0, None)]))
        self.assertIn("no climbs", said)
        self.assertEqual({p[2] for p in route["points"]}, {0.0})

    def test_not_a_gpx(self):
        with self.assertRaises(SystemExit):
            self.run_("hello")

    def test_turns(self):
        line = [(-10, 0, 0), (-6, 0, 5), (-5, 0.5, 6), (-4, 0.5, 7), (0, 0, 10), (0, 5, 40), (3, 9, 30)]
        os.makedirs(osm.CACHE)
        for t in osm.tiles_for([[LAT + n * DEG, LON + e * DEG] for n, e, _ in line]):
            with open(osm.path(t), "w") as f:
                json.dump({"elements": WAYS}, f)
        route, _ = self.run_(gpx(line), "--cues", "--offline")
        # The right turn into Hill Road, and nothing for the bend in the road or the driveway.
        self.assertEqual([(c[1], c[2]) for c in route["cues"]], [("R", "Hill Road"), ("TOP", "Hill Road"), ("END", "")])
        turn = route["points"][route["cues"][0][0]]
        self.assertLess(build_route.metres(turn, (LAT, LON)), 15)

    def test_map_tiles_that_are_missing_are_named_before_anything_is_written(self):
        with self.assertRaises(SystemExit) as e:
            self.run_(gpx([(-10, 0, 0), (0, 0, 0)]), "--cues", "--offline")
        self.assertIn("not in cache", str(e.exception))
        self.assertEqual(os.listdir(self.dir), ["a ride.gpx"])


class FallbackMap(unittest.TestCase):
    def test_the_file_the_app_reads(self):
        with tempfile.TemporaryDirectory() as d:
            cache, osm.CACHE = osm.CACHE, os.path.join(d, "cache")
            self.addCleanup(setattr, osm, "CACHE", cache)
            os.makedirs(osm.CACHE)
            area = (LAT - 0.02, LON - 0.02, LAT + 0.02, LON + 0.02)
            peak = {"id": 9, "type": "node", "lat": LAT, "lon": LON, "tags": {"natural": "peak", "name": "High Point", "ele": "1871"}}
            for tile in osm.tiles_in(*area):
                for kind, what in (("ways", WAYS), ("water", []), ("labels", [peak])):
                    with open(osm.path(tile, kind), "w") as f:
                        json.dump({"elements": what}, f)
            out = os.path.join(d, "assets", "ways.bin")
            with contextlib.redirect_stdout(io.StringIO()):
                build_map.main([str(x) for x in area], out)
            with open(out, "rb") as f:
                data = f.read()
        at = 0

        def take(fmt):
            nonlocal at
            v = struct.unpack_from("<" + fmt, data, at)
            at += struct.calcsize("<" + fmt)
            return v if len(v) > 1 else v[0]
        text = lambda: take("%ds" % take("H")).decode()
        self.assertEqual(take("5s"), b"SMAP1")
        names = [text() for _ in range(take("i"))]
        self.assertEqual(names, ["Main Street", "Hill Road"])
        ways = []
        for _ in range(take("i")):
            cls, _, name, n = take("B"), take("B"), take("i"), take("H")
            ways.append((cls, names[name] if name >= 0 else None, take("%di" % (2 * n))[:2]))
        self.assertEqual(ways, [(3, None, (33296000, -116899500)), (2, "Main Street", (33290000, -116900000)), (2, "Hill Road", (33300000, -116900000))])
        self.assertEqual(take("i"), 1)
        self.assertEqual((take("B"), take("i"), take("i"), take("i"), text()), (0, 33300000, -116900000, 1871, "High Point"))
        self.assertEqual(at, len(data))


class Tiles(unittest.TestCase):
    def test_a_tile_holds_its_points(self):
        for lat, lon in ((33.3, -116.9), (-12.34, 5.55), (48.1, 11.05)):
            s, w, n, e = map(float, osm.box(osm.cell(lat, lon)).split(","))
            self.assertTrue(s <= lat < n and w <= lon < e, (lat, lon))


if __name__ == "__main__":
    unittest.main()
