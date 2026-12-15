"""The Varia's radar stream in a ride log, turned into vehicles, tracks and overtakes.

    python3 tools/radar/radar.py ride.log        one JSON object per overtake

Standard library only. docs/varia-rearvue-820.md describes the protocol; the rules for an overtake are in classify().

The stream (`radar 3204 <hex>`, characteristic 6a4e3204, as the app logs every notification except the 2-byte idle
ones):
  byte 0  kind: 0x06 a status record; 0x02 the last (or only) part of a scan's target list; 0x00 a part that is
          followed by another (a notification holds 20 bytes, two targets; a scan with more is sent in parts)
  byte 1  the scan's number, 6 bits, in a rotated order: (b >> 4) | ((b & 0x0c) << 2). All parts of a scan carry
          the same number, and the status record of that moment too.
  then 9 bytes a target:
    0     id: one vehicle keeps it for as long as the radar follows it
    1     class (26, 16, 23, 36 seen): goes with the size template
    2-4   24 bits little-endian: bits 0-10 x (signed, 0.1 m, lateral), bits 11-23 y (signed, 0.1 m, behind the bike)
    5, 6  length, width of the template, 0.25 m (4.0 x 1.75, 15.0 x 2.25, 2.0 x 1.0; 0 x 0 while not yet sized)
    7     vy, signed, 0.5 m/s: the rate of change of y. Negative: it is closing.
    8     0x80 in every record seen
  status record, 6 bytes: 06 <scan> 05 00 00 <own speed, 0.25 m/s>.
"""
import bisect
import collections
import json
import statistics
import sys
import time

Target = collections.namedtuple("Target", "id cls y x length width vy")
Frame = collections.namedtuple("Frame", "kind seq last targets own_speed")       # kind: "targets", "status", "other"
Scan = collections.namedtuple("Scan", "t seq targets parts")
Fix = collections.namedtuple("Fix", "t lat lon speed acc")

SEQ_MOD = 64


def seq_of(b):
    return (b >> 4) | ((b & 0x0c) << 2)


def decode_frame(v):
    """One notification. Returns a Frame, or None for bytes that are no record of the stream at all."""
    if len(v) < 2:
        return None
    kind, seq = v[0], seq_of(v[1])
    if kind == 0x06:
        own = v[5] * 0.25 if len(v) == 6 and v[2] == 0x05 else None
        return Frame("status", seq, True, (), own)
    if kind not in (0x00, 0x02) or (len(v) - 2) % 9 != 0:
        return Frame("other", seq, True, (), None)
    targets = []
    for o in range(2, len(v), 9):
        packed = v[o + 2] | v[o + 3] << 8 | v[o + 4] << 16
        x = packed & 0x7ff
        x -= 0x800 if x & 0x400 else 0
        y = (packed >> 11) & 0x1fff
        y -= 0x2000 if y & 0x1000 else 0
        vy = v[o + 7] - 256 if v[o + 7] > 127 else v[o + 7]
        targets.append(Target(v[o], v[o + 1], y * 0.1, x * 0.1, v[o + 5] * 0.25, v[o + 6] * 0.25, vy * 0.5))
    return Frame("targets", seq, kind == 0x02, tuple(targets), None)


def scans(frames):
    """(t, Frame) of kind "targets" in log order -> Scan, one per scan of the radar: the parts put together.

    A part that is not followed by the rest of its scan (the last part lost, or the log cut) is given up as it is.
    """
    pending = None                       # [t, seq, targets, parts]
    for t, f in frames:
        if f.kind != "targets":
            continue
        if pending is not None and pending[1] != f.seq:
            yield Scan(pending[0], pending[1], tuple(pending[2]), pending[3])
            pending = None
        if pending is None:
            pending = [t, f.seq, [], 0]
        pending[2].extend(f.targets)
        pending[3] += 1
        if f.last:
            yield Scan(pending[0], pending[1], tuple(pending[2]), pending[3])
            pending = None
    if pending is not None:
        yield Scan(pending[0], pending[1], tuple(pending[2]), pending[3])


# ---- tracks ----

TRACK_GAP_MS = 1500          # an id not seen for this long, seen again, is another vehicle (ids are reused)
JUMP_M = 15.0                # ... and so is one that is suddenly this far from where it was a moment ago (with its speed allowed for)


class Track:
    def __init__(self, tid):
        self.id = tid
        self.t, self.y, self.x, self.vy = [], [], [], []
        self.cls = collections.Counter()
        self.size = collections.Counter()
        self.jumps = 0               # steps in y that the reported speed does not explain

    def add(self, t, g):
        if self.t:
            dt = (t - self.t[-1]) / 1000.0
            if abs(g.y - (self.y[-1] + self.vy[-1] * dt)) > 5.0 + 3.0 * dt:
                self.jumps += 1
        self.t.append(t); self.y.append(g.y); self.x.append(g.x); self.vy.append(g.vy)
        self.cls[g.cls] += 1
        if g.length:
            self.size[(g.length, g.width)] += 1

    first_t = property(lambda s: s.t[0])
    last_t = property(lambda s: s.t[-1])
    duration_s = property(lambda s: (s.t[-1] - s.t[0]) / 1000.0)


def tracks(scan_list):
    """Scans -> Tracks in order of their end. A track is one id from the scan it first appears in to the last scan
    that has it, with no gap over TRACK_GAP_MS and no jump over JUMP_M beyond what its speed explains."""
    live, done = {}, []
    for s in scan_list:
        for g in s.targets:
            tr = live.get(g.id)
            if tr is not None:
                dt = (s.t - tr.last_t) / 1000.0
                if s.t - tr.last_t > TRACK_GAP_MS or abs(g.y - (tr.y[-1] + tr.vy[-1] * dt)) > JUMP_M + 3.0 * dt:
                    done.append(tr)
                    tr = None
            if tr is None:
                tr = live[g.id] = Track(g.id)
            tr.add(s.t, g)
        for tid in [k for k, tr in live.items() if s.t - tr.last_t > TRACK_GAP_MS]:
            done.append(live.pop(tid))
    done.extend(live.values())
    done.sort(key=lambda tr: tr.last_t)
    return done


# ---- what became of a track ----

MIN_SCANS = 8                # fewer, or under MIN_TRACK_S, is a flicker: nothing is concluded from it
MIN_TRACK_S = 1.0
LOST_Y_M = 10.0              # lost while closing within this distance of the radar, and
LOST_S = 1.5                 # ... so fast that it would have been level within this time: it passed (the second kind of evidence)
CLOSING_MS = 1.0             # "closing" / "falling back": at least this, as the mean of vy over the track's last second
LANE_X_M = 6.0               # a pass further to the side than this is on another line (a parallel road, the far lanes)
RIDER_MOVING_MS = 1.5        # GPS speed at the pass; below it the rider stands and nothing is an overtake
FELL_BACK_M = 5.0
FIX_MAX_AGE_MS = 3000
MAX_ACCURACY_M = 20.0

Event = collections.namedtuple("Event", "t lat lon rider_ms closing_ms vehicle_ms tracked_s first_y_m x_m length_m width_m "
                                        "cls evidence track_id")
ENDINGS = ("overtake", "standing", "no_fix", "other_line", "fell_back", "lost_closing", "following", "flicker", "link_lost")


def position(fixes, times, t):
    """The rider at time t: (lat, lon, speed) between the two fixes around it, or None when either is missing, older
    than FIX_MAX_AGE_MS, or worse than MAX_ACCURACY_M."""
    i = bisect.bisect_left(times, t)
    if i == 0 or i >= len(fixes):
        return None
    a, b = fixes[i - 1], fixes[i]
    if t - a.t > FIX_MAX_AGE_MS or b.t - t > FIX_MAX_AGE_MS or a.acc >= MAX_ACCURACY_M or b.acc >= MAX_ACCURACY_M:
        return None
    w = (t - a.t) / float(b.t - a.t) if b.t > a.t else 0.0
    return (a.lat + (b.lat - a.lat) * w, a.lon + (b.lon - a.lon) * w, a.speed + (b.speed - a.speed) * w)


def tail_vy(tr, window_ms=1000):
    return statistics.mean(v for t, v in zip(tr.t, tr.vy) if tr.last_t - t <= window_ms)


def crossing(tr):
    """The moment the vehicle drew level with the radar: (time, index of the first scan at y <= 0), or None."""
    for i, y in enumerate(tr.y):
        if y <= 0:
            if i == 0:
                return tr.t[0], 0
            y0, t0, t1 = tr.y[i - 1], tr.t[i - 1], tr.t[i]
            return (t0 + (t1 - t0) * (y0 / (y0 - y)) if y0 > y else t1), i
    return None


def closing_speed(tr, upto):
    """How fast it came, m/s, positive: the median of -vy over the two seconds before scan `upto`, while still behind."""
    v = [-tr.vy[i] for i in range(upto) if tr.t[upto] - tr.t[i] <= 2000 and tr.y[i] > 0]
    return statistics.median(v) if v else -tr.vy[upto]


LINK_LOST_MS = 20_000        # the app hears of a dead radar link only 4 to 17 s after its last frame (it closes a silent link
                             # itself after 15 s)


def classify(tr, fixes, times, link_down=(), scan_times=None):
    """What became of one track: (ending, Event or None). The rules, in order:

    flicker       fewer than MIN_SCANS scans or under MIN_TRACK_S: no conclusion.
    link_lost     the radar stream stopped with the track in it and the link then went down: no scan came after the
                  track's last one, and the disconnect followed within LINK_LOST_MS. No conclusion. (`scan_times`,
                  sorted: every scan's time; without it only the time limit is applied.)
    The track ended at the bike: it reached y <= 0 (it drew level: "crossed"), or it was lost within LOST_Y_M while
    closing by CLOSING_MS or more and fast enough to be level within LOST_S ("lost close"). Then:
      other_line  ... but more than LANE_X_M to the side at that moment: a vehicle on a parallel road or far lane.
      no_fix      ... no usable GPS fix at that moment.
      standing    ... the rider was slower than RIDER_MOVING_MS: traffic passing a standing bike is not an overtake.
      overtake    otherwise. This is the event.
    The track ended behind the bike:
      fell_back     its distance had grown FELL_BACK_M from its nearest, or it was receding by CLOSING_MS at the end.
      lost_closing  it was still closing by CLOSING_MS when it vanished: turned off, hidden, or lost. Not told apart.
      following     neither: it kept its distance until it vanished.
    """
    if len(tr.t) < MIN_SCANS or tr.duration_s < MIN_TRACK_S:
        return "flicker", None
    for d in link_down:
        if 0 <= d - tr.last_t <= LINK_LOST_MS:
            after = 0 if scan_times is None else bisect.bisect_right(scan_times, d) - bisect.bisect_right(scan_times, tr.last_t)
            if after == 0:
                return "link_lost", None
    tail = tail_vy(tr)
    cross = crossing(tr)
    if cross is None and tr.y[-1] <= LOST_Y_M and tail <= -CLOSING_MS and tr.y[-1] / -tail <= LOST_S:
        closing = -tail
        cross = (tr.last_t + 1000.0 * tr.y[-1] / closing, len(tr.t) - 1)
        evidence = "lost close"
    elif cross is not None:
        closing = closing_speed(tr, cross[1])
        evidence = "crossed"
    if cross is not None:
        t_pass, i = cross
        x = statistics.median(tr.x[max(0, i - 4):i + 1])
        if abs(x) > LANE_X_M:
            return "other_line", None
        at = position(fixes, times, t_pass)
        if at is None:
            return "no_fix", None
        if at[2] < RIDER_MOVING_MS:
            return "standing", None
        size = tr.size.most_common(1)[0][0] if tr.size else (0.0, 0.0)
        return "overtake", Event(int(t_pass), at[0], at[1], at[2], closing, at[2] + closing, (t_pass - tr.first_t) / 1000.0,
                                 tr.y[0], x, size[0], size[1], tr.cls.most_common(1)[0][0], evidence, tr.id)
    if tr.y[-1] - min(tr.y) >= FELL_BACK_M or tail >= CLOSING_MS:
        return "fell_back", None
    if tail <= -CLOSING_MS:
        return "lost_closing", None
    return "following", None


# ---- reading a log ----

class Ride:
    """What one log holds for this: frames, fixes, the alerts the app sounded, and when the radar link was up."""

    def __init__(self):
        self.frames = []         # (t, Frame)
        self.fixes = []          # Fix
        self.alerts = []         # times of `sound radar`
        self.link = []           # (t, "up" | "down") from `ble RADAR state=`
        self.undecoded = 0

    def scans(self):
        return list(scans(self.frames))

    def link_down(self):
        return [t for t, s in self.link if s == "down"]


def read(path):
    """Reads one ride log. Every line is `<unix ms> <kind> <rest>`; lines that are damaged or of no use here are skipped."""
    ride = Ride()
    with open(path, encoding="utf-8", errors="replace") as log:
        for line in log:
            f = line.split()
            try:
                t, kind, f = int(f[0]), f[1], f[2:]
                if kind == "radar" and len(f) == 2 and f[0] == "3204":
                    frame = decode_frame(bytes.fromhex(f[1]))
                    if frame is None or frame.kind == "other":
                        ride.undecoded += 1
                    if frame is not None:
                        ride.frames.append((t, frame))
                elif kind == "gps":
                    kv = dict(x.split("=", 1) for x in f[2:] if "=" in x)
                    ride.fixes.append(Fix(t, float(f[0]), float(f[1]), float(kv["spd"]), float(kv["acc"])))
                elif kind == "sound" and f[0] == "radar":
                    ride.alerts.append(t)
                elif kind == "ble" and f[0] == "RADAR" and f[1] in ("state=2", "state=0"):
                    ride.link.append((t, "up" if f[1] == "state=2" else "down"))
            except (ValueError, IndexError, KeyError):
                continue
    return ride


def analyse(ride):
    """-> (scans, tracks, [(track, ending, event or None)])."""
    sc = ride.scans()
    trs = tracks(sc)
    times = [f.t for f in ride.fixes]
    down = ride.link_down()
    scan_times = [s.t for s in sc]
    return sc, trs, [(tr,) + classify(tr, ride.fixes, times, down, scan_times) for tr in trs]


def main(argv):
    if len(argv) != 2:
        print("usage: radar.py <ride log>   (one JSON object per overtake on stdout)")
        return 2
    _, _, results = analyse(read(argv[1]))
    for _, ending, e in results:
        if e is not None:
            d = e._asdict()
            d["time"] = time.strftime("%Y-%m-%dT%H:%M:%S", time.localtime(e.t / 1000))
            d["closing_kmh"] = round(e.closing_ms * 3.6, 1)
            d["vehicle_kmh"] = round(e.vehicle_ms * 3.6, 1)
            print(json.dumps({k: (round(v, 6) if isinstance(v, float) else v) for k, v in d.items()}, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
