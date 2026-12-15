"""`python3 -m unittest` in this directory: made-up frame sequences for every rule, and the generated stream of synthetic.py."""
import os
import tempfile
import unittest

import radar
import synthetic
from synthetic import FIXTURE, LAT, LON, T0, notifications, target


class Sim:
    """A road behind the bike: vehicles as (id, y at t=0, speed of y in m/s, x, lifetime), scanned every 100 ms."""

    def __init__(self):
        self.frames, self.n = [], 0

    def run(self, seconds, vehicles, start_s=0.0):
        for k in range(int(seconds * 10)):
            s = start_s + k / 10.0
            now = []
            for v in vehicles:
                tid, y0, vy, x = v[0], v[1], v[2], v[3] if len(v) > 3 else -2.5
                born, dies = (v[4] if len(v) > 4 else 0.0), (v[5] if len(v) > 5 else 1e9)
                y = y0 + vy * (s - born)
                if born <= s < dies and y > -4.0:
                    now.append(target(tid, y, vy, x))
            if now:
                for part in notifications(self.n, now):
                    self.frames.append((T0 + int(s * 1000), radar.decode_frame(part)))
            self.n += 1
        return self

    def tracks(self):
        return radar.tracks(list(radar.scans(self.frames)))


def fixes(seconds, speed=5.0, acc=3.0):
    return [radar.Fix(T0 + 1000 * s, LAT + s * speed / 110540.0, LON, speed, acc) for s in range(-5, seconds + 5)]


def endings(sim, speed=5.0, acc=3.0, link_down=()):
    fx = fixes(120, speed, acc)
    return [radar.classify(tr, fx, [f.t for f in fx], link_down) for tr in sim.tracks()]


class Stream(unittest.TestCase):
    def test_the_records(self):
        # The example of docs/varia-rearvue-820.md: one car 71.1 m back, 6.2 m to the left, closing at 8 m/s, 4 x 1.75 m.
        self.assertEqual(target(56, 71.1, -8.0, -6.2).hex(), "381ac23f161007f080")
        f = radar.decode_frame(bytes.fromhex("024c381ac23f161007f080"))
        self.assertEqual((f.kind, f.last, len(f.targets)), ("targets", True, 1))
        g = f.targets[0]
        self.assertEqual((g.id, g.cls, round(g.y, 1), round(g.x, 1), g.length, g.width, g.vy), (56, 26, 71.1, -6.2, 4.0, 1.75, -8.0))
        # a status record: scan 50, own speed 0x0f quarter metres a second
        s = radar.decode_frame(bytes.fromhex("068c0500000f"))
        self.assertEqual((s.kind, s.own_speed), ("status", 3.75))
        # the scan number counts f8, 0c, 1c, ...: its low four bits are the high nibble
        self.assertEqual([radar.seq_of(b) for b in (0xf8, 0x0c, 0x1c, 0xfc, 0x00, 0x10)], [47, 48, 49, 63, 0, 1])
        self.assertEqual(radar.decode_frame(bytes.fromhex("02c0")).targets, ())          # an empty scan (the app does not log these)
        self.assertEqual(radar.decode_frame(bytes.fromhex("068c010000")).kind, "status")
        self.assertEqual(radar.decode_frame(bytes.fromhex("0210aabb")).kind, "other")
        self.assertIsNone(radar.decode_frame(b"\x02"))

    def test_a_scan_with_more_than_two_targets_comes_in_parts(self):
        parts = notifications(5, [target(1, 20, -3), target(2, 40, -3), target(3, 60, -3), target(4, 80, -3), target(5, 99, -3)])
        self.assertEqual([len(p) for p in parts], [20, 20, 11])
        self.assertEqual([p[0] for p in parts], [0, 0, 2])
        frames = [(T0 + i, radar.decode_frame(p)) for i, p in enumerate(parts)]
        frames += [(T0 + 100, radar.decode_frame(p)) for p in notifications(6, [target(1, 19.7, -3)])]
        sc = list(radar.scans(frames))
        self.assertEqual([(s.seq, s.parts, [g.id for g in s.targets]) for s in sc], [(5, 3, [1, 2, 3, 4, 5]), (6, 1, [1])])
        # a last part that never came: the scan is taken as far as it went, and the next one is not mixed into it
        sc = list(radar.scans(frames[:2] + frames[3:]))
        self.assertEqual([(s.seq, [g.id for g in s.targets]) for s in sc], [(5, [1, 2, 3, 4]), (6, [1])])


class Rules(unittest.TestCase):
    def test_a_car_that_overtakes(self):
        # 60 m back, 8 m/s faster than the bike, 2.5 m to the left; the bike at 5 m/s.
        (ending, e), = endings(Sim().run(12, [(7, 60.0, -8.0)]))
        self.assertEqual(ending, "overtake")
        self.assertEqual((e.evidence, e.track_id, e.closing_ms, e.vehicle_ms, e.first_y_m, e.x_m), ("crossed", 7, 8.0, 13.0, 60.0, -2.5))
        self.assertAlmostEqual((e.t - T0) / 1000.0, 7.5, delta=0.11)                 # level after 60 m at 8 m/s
        self.assertAlmostEqual(e.tracked_s, 7.5, delta=0.11)
        self.assertAlmostEqual(e.lat, LAT + 7.5 * 5.0 / 110540.0, places=6)           # where the bike was at that moment

    def test_lost_just_before_it_was_level(self):
        # The radar drops a fast car 2 m short (it would have been level in a fifth of a second): still a pass.
        (ending, e), = endings(Sim().run(12, [(7, 60.0, -10.0, -2.5, 0.0, 5.8)]))
        self.assertEqual((ending, e.evidence), ("overtake", "lost close"))
        self.assertAlmostEqual((e.t - T0) / 1000.0, 6.0, delta=0.15)
        # Dropped 8 m back at a crawl (level only in four seconds): not known to have passed.
        (ending, e), = endings(Sim().run(40, [(7, 60.0, -2.0, -2.5, 0.0, 26.0)]))
        self.assertEqual((ending, e), ("lost_closing", None))

    def test_what_is_not_an_overtake(self):
        one = lambda *v, **kw: endings(Sim().run(v[0], [v[1:]]), **kw)[0][0]
        self.assertEqual(one(10, 7, 80.0, -8.0, -2.5, 0.0, 6.0), "lost_closing")       # turned off (or was hidden) 32 m back
        self.assertEqual(one(30, 7, 30.0, 0.0, -1.0, 0.0, 25.0), "following")          # sat 30 m behind and then was gone
        self.assertEqual(one(20, 7, 20.0, 1.5), "fell_back")                             # slower than the bike
        self.assertEqual(one(12, 7, 60.0, -8.0, -25.0), "other_line")                    # drew level 25 m to the side: another road
        self.assertEqual(one(12, 7, 60.0, -8.0, speed=0.4), "standing")                  # passed a bike that stood
        self.assertEqual(one(12, 7, 60.0, -8.0, acc=40.0), "no_fix")                     # nobody knows where that was
        self.assertEqual(one(10, 7, 40.0, -8.0, -2.5, 0.0, 0.5), "flicker")              # half a second of a target
        # came up, sat behind for a while, dropped back: its nearest was 10 m, and it never was level
        s = Sim().run(5, [(7, 60.0, -10.0)]).run(10, [(7, 10.0, 0.0)], start_s=5).run(10, [(7, 10.0, 2.0, -2.5, 15.0)], start_s=15)
        self.assertEqual([e for e, _ in endings(s)], ["fell_back"])
        # the link went down with a car 40 m back and closing: nothing is concluded
        self.assertEqual(endings(Sim().run(10, [(7, 80.0, -8.0, -2.5, 0.0, 5.0)]), link_down=[T0 + 5500])[0][0], "link_lost")
        # ... as the app hears of it: 4 to 17 s after the last frame, with no scan in between. With a scan after the
        # track's last one the radar was still talking, and the track ended by itself.
        sim = Sim().run(10, [(7, 80.0, -8.0, -2.5, 0.0, 5.0)])
        tr, = sim.tracks()
        fx = [radar.Fix(tr.t[0] + 1000 * i, LAT, LON, 5.0, 3.0) for i in range(40)]
        classify = lambda down, scans: radar.classify(tr, fx, [f.t for f in fx], [tr.last_t + down], scans)[0]
        self.assertEqual(classify(4000, [tr.last_t]), "link_lost")
        self.assertEqual(classify(17000, [tr.last_t]), "link_lost")
        self.assertNotEqual(classify(4000, [tr.last_t, tr.last_t + 1000]), "link_lost")
        self.assertNotEqual(classify(25000, [tr.last_t]), "link_lost")

    def test_ids_are_reused_and_two_cars_at_once_are_two_events(self):
        # id 7 passes; twenty seconds later the radar gives the same number to another car. And a second car close behind the first.
        s = Sim().run(10, [(7, 60.0, -8.0), (9, 75.0, -8.0, -2.8)]).run(10, [(7, 70.0, -9.0, -2.5, 30.0)], start_s=30)
        got = endings(s)
        self.assertEqual([e for e, _ in got], ["overtake"] * 3)
        self.assertEqual([round((ev.t - T0) / 1000.0) for _, ev in got], [8, 9, 38])
        self.assertEqual([ev.track_id for _, ev in got], [7, 9, 7])
        # the same number, 40 m further back from one scan to the next: not the same vehicle
        j = Sim().run(3, [(7, 30.0, -2.0)]).run(3, [(7, 80.0, -2.0, -2.5, 3.0)], start_s=3)
        self.assertEqual(len(j.tracks()), 2)


class WholeLog(unittest.TestCase):
    def test_the_fixture_is_what_the_generator_makes(self):
        with open(FIXTURE) as f:
            self.assertEqual(f.read().splitlines(), synthetic.fixture())

    def test_the_generated_stream(self):
        ride = radar.read(FIXTURE)
        self.assertEqual((ride.undecoded, len(ride.fixes), len(ride.alerts), ride.link), (0, 45, 2, [(T0, "up")]))
        sc, trs, results = radar.analyse(ride)
        self.assertEqual(max(len(s.targets) for s in sc), 5)
        self.assertEqual(max(s.parts for s in sc), 3)
        self.assertEqual({tr.id: ending for tr, ending, _ in results},
                         {10: "overtake", 11: "overtake", 12: "overtake", 13: "overtake", 14: "overtake", 20: "lost_closing", 21: "overtake", 22: "following"})
        events = {e.track_id: e for _, _, e in results if e}
        self.assertEqual((events[12].length_m, events[12].closing_ms, events[12].vehicle_ms), (15.0, 8.0, 12.0))
        self.assertAlmostEqual((events[10].t - T0) / 1000.0, 3.0 + 90.0 / 8.0, delta=0.13)

    def test_damaged_and_foreign_lines_are_skipped(self):
        lines = ["start version=0.1 model=test", "radar 3204 024c" + target(56, 71.1, -8.0).hex(), "radar 3204 068c0500000f",
                 "radar 3204 zz", "radar 3204 024c00 and more words", "radar link connect", "radar 2f14 0100ff13", "radar",
                 "sound radar sent=true", "sound turn L Some Road sent=true", "sound", "ble RADAR state=2 status=0", "gps 1.0", "gps x y spd=1 acc=2",
                 "gps 10.000000 -30.000000 alt=10.0 acc=3.0 spd=5.00 brg=270 sacc=0.50 bacc=5", "ble RADAR state=0 status=8"]
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "ride.log")
            with open(path, "w") as f:
                f.write("no line of a log\n\n" + "".join("%d %s\n" % (T0 + 1000 * i, body) for i, body in enumerate(lines)) + "19000000")
            ride = radar.read(path)
        self.assertEqual((len(ride.frames), len(ride.fixes), len(ride.alerts), [s for _, s in ride.link]), (2, 1, 1, ["up", "down"]))


if __name__ == "__main__":
    unittest.main()
