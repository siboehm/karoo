"""Reads the app's raw ride logs, finds the rides in them, and turns a ride into one sample a second.

A log is text, one event a line: `<unix ms> <kind> <rest>`. The app starts a new file each time it starts, so a ride
can be spread over several files and one file can hold several rides. The kinds used here:

    gps <lat> <lon> alt= acc= spd= brg= sacc= bacc=     one GPS fix a second
    baro <hPa>                                          air pressure, once a second
    hr 2a37 <hex>                                       a heart rate notification, as the strap sent it
    power 2a63 <hex>                                    a power notification, as a Bluetooth meter sent it
    power ant pwr=<W> cad=<rpm> ...                     the same from an ANT+ power meter
    nofix pwr=<W> cad=<rpm>                             a second ridden without a usable GPS fix: the cranks turned
    indoor on|off, trainer pwr= cad= spd= ...           a ride on a smart trainer
    ride end (button) ...                               END RIDE was pressed
    ride end (after N min standing) ...                 the app ended the ride by itself
    ride continue-previous ...                          the end is taken back: the ride before goes on
    altitude calibrated to route <m>                    the height at the start of a route
    start ..., SIMULATION ...                           the app started; what follows is not a ride

What a ride is:

1. Movement is decided as in the app (`Motion` in Engine.kt), see `Mover`.
2. Ten seconds of movement on end make a moving span.
3. Spans less than two hours apart are one ride. Two hours standing end it.
4. `ride end` ends a ride at once; `ride continue-previous` joins across any gap.

Python 3.9+, standard library only.
"""
import bisect
import collections
import datetime
import os
import re
import statistics

NAME_RE = re.compile(r"^ride-\d{8}-\d{6}Z?(-\d{1,6})?\.log\Z")      # the names the app gives its logs

MOVING_MS = 1.0                  # m/s; a speed above this is movement, if it can be believed
MAX_ACCURACY_M = 20.0            # a fix worse than this says nothing about speed or place
MAX_FIX_GAP_MS = 5000            # seconds without a fix beyond this are a gap: no distance is added across it
SPAN_MIN_MS = 10_000
NEW_RIDE_AFTER_MS = 2 * 3600_000
BLIND_JOIN_MS = 5 * 60_000       # pedalling without a fix counts only this close to movement the GPS saw
ASCENT_STEP_M = 1.5              # climbing is counted in steps of this, so that noise does not add up
POWER_HOLD_MS, POWER_GONE_MS, CADENCE_HOLD_MS, HR_HOLD_MS = 4500, 15_000, 3500, 5000
EARLIEST_MS = 1_704_067_200_000  # 2024-01-01: a line before this was written before the clock was set


class Mover:
    """Whether a GPS speed is movement. Lying still indoors the chip reports 5 to 9 km/h now and then, but then also
    states a large uncertainty (`sacc`). So a speed is *believed* when it is larger than its uncertainty and *sure*
    when it is more than twice that. The bike rolls from one sure fix, or the third believed one on end, until a
    minute has passed without a believed fix; while it rolls, every fix above 1 m/s counts."""

    ROLLING_MS = 60_000

    def __init__(self):
        self.believed_at = self.last = None
        self.run = 0

    def speed(self, t, speed, accuracy, sacc):
        """The speed to use for this fix: the logged one while the bike rolls, otherwise 0."""
        if self.last is not None and not 0 <= t - self.last < MAX_FIX_GAP_MS:
            self.run = 0
        self.last = t
        if accuracy >= MAX_ACCURACY_M:
            self.run = 0
            return 0.0
        believed = sacc >= 0 and speed > MOVING_MS and speed > sacc
        self.run = self.run + 1 if believed else 0
        if believed and (speed > 2 * sacc or self.run >= 3 or self._rolling(t)):
            self.believed_at = t
        return speed if self._rolling(t) else 0.0

    def _rolling(self, t):
        return self.believed_at is not None and 0 <= t - self.believed_at <= self.ROLLING_MS


class Series:
    """Values with their times, and "the latest one no older than"."""

    def __init__(self):
        self.t, self.v = [], []

    def add(self, t, v):
        self.t.append(t)
        self.v.append(v)

    def last(self, t, max_age_ms):
        i = bisect.bisect_right(self.t, t) - 1
        return self.v[i] if i >= 0 and t - self.t[i] <= max_age_ms else None

    def between(self, a, b):
        return self.v[bisect.bisect_left(self.t, a):bisect.bisect_right(self.t, b)]


def fields(words):
    """{key: number} of `key=number` words; other words are left out."""
    out = {}
    for w in words:
        key, eq, value = w.partition("=")
        if eq:
            try:
                out[key] = float(value)
            except ValueError:
                pass
    return out


def decode_hr(b):
    """Bluetooth Heart Rate Measurement (0x2A37) -> beats a minute, or 0."""
    if len(b) >= 3 and b[0] & 1:
        return b[1] | b[2] << 8
    return b[1] if len(b) >= 2 and not b[0] & 1 else 0


def decode_power(b):
    """Bluetooth Cycling Power Measurement (0x2A63) -> (watts, crank turns or None, time of the last turn in 1/1024 s)."""
    if len(b) < 4:
        return None
    flags, watts = b[0] | b[1] << 8, b[2] | b[3] << 8
    watts = 0 if watts >= 0x8000 else watts
    o = 4 + (1 if flags & 0x01 else 0) + (2 if flags & 0x04 else 0) + (6 if flags & 0x10 else 0)
    if flags & 0x20 and len(b) >= o + 4:
        return watts, b[o] | b[o + 1] << 8, b[o + 2] | b[o + 3] << 8
    return watts, None, None


Fix = collections.namedtuple("Fix", "t lat lon alt acc speed dist")           # dist: metres ridden up to this fix
Sample = collections.namedtuple("Sample", "t lat lon alt dist speed moving hr power cadence")
Span = collections.namedtuple("Span", "start end kind")                       # kind: "gps", "blind" or "trainer"


class Logs:
    """Everything read from a set of logs, in time order."""

    def __init__(self, sea_level_offset_m=0.0):
        self.sea_level_offset_m = sea_level_offset_m   # added to GPS heights, which are above the ellipsoid, not the sea
        self.fixes, self.spans, self.marks = [], [], []
        self.baro, self.hr, self.power, self.cadence, self.trainer = Series(), Series(), Series(), Series(), Series()
        self.blind = []                  # seconds ridden on the cranks alone
        self.calibrations = []           # (t, metres)
        self.last_ms = 0
        self.skipped_lines = 0
        self.simulated = []              # names of logs left out because they are simulations

    # ---- reading ----

    def read(self, path):
        with open(path, encoding="utf-8", errors="replace") as f:
            lines = f.read().split("\n")
        if any(" SIMULATION " in line[:40] for line in lines):
            self.simulated.append(os.path.basename(path))
            return
        self._mover, self._crank, self._indoor = Mover(), None, False
        for line in lines[:-1]:          # the last piece is empty, or a line the app had not finished writing
            stamp, _, body = line.partition(" ")
            kind, _, rest = body.partition(" ")
            try:
                t = int(stamp)
                if t < EARLIEST_MS:
                    continue
                self._line(t, kind, rest.split(), rest)
                self.last_ms = max(self.last_ms, t)
            except (ValueError, KeyError, IndexError):
                self.skipped_lines += 1

    def _line(self, t, kind, f, rest):
        if kind == "gps" and len(f) >= 3 and "=" in f[2]:
            kv = fields(f[2:])
            lat, lon = float(f[0]), float(f[1])
            speed = self._mover.speed(t, kv["spd"], kv["acc"], kv.get("sacc", 0.0))
            dist = 0.0
            if self.fixes:
                prev = self.fixes[-1]
                dt = t - prev.t
                dist = prev.dist + (speed * dt / 1000 if speed > MOVING_MS and 0 < dt < MAX_FIX_GAP_MS else 0.0)
            self.fixes.append(Fix(t, lat, lon, kv["alt"], kv["acc"], speed, dist))
        elif kind == "baro":
            hpa = float(f[0])
            if 300 <= hpa <= 1100:
                self.baro.add(t, 44330.0 * (1 - (hpa / 1013.25) ** 0.1903))      # height in the standard atmosphere
        elif kind == "hr" and f[0] == "2a37":
            bpm = decode_hr(bytes.fromhex(f[1]))
            if bpm:
                self.hr.add(t, bpm)
        elif kind == "power" and f[0] == "2a63":
            got = decode_power(bytes.fromhex(f[1]))
            if got:
                self._bluetooth_power(t, *got)
        elif kind == "power" and f[0] == "ant":
            kv = fields(f[1:])
            self.power.add(t, int(kv["pwr"]))
            self.cadence.add(t, int(kv["cad"]))
        elif kind == "nofix":
            kv = fields(f)
            if kv.get("pwr", 0) > 0 or kv.get("cad", 0) > 0:
                self.blind.append(t)
        elif kind == "indoor":
            self._indoor = f[0] == "on"
        elif kind == "trainer" and self._indoor and f and f[0].startswith("pwr="):
            kv = fields(f)
            self.power.add(t, int(kv["pwr"]))
            self.cadence.add(t, int(kv["cad"]))
            self.trainer.add(t, kv["spd"])
        elif kind == "ride" and f[0] == "end":
            after = re.match(r"end \(after (\d{1,6}) min", rest)
            self.marks.append((t, "stale", t - int(after.group(1)) * 60_000) if after else (t, "end", None))
        elif kind == "ride" and f[0] == "continue-previous":
            self.marks.append((t, "continue", None))
        elif kind == "altitude" and rest.startswith("calibrated to route"):
            self.calibrations.append((t, float(f[-1])))
        elif kind == "start":
            self._mover, self._crank, self._indoor = Mover(), None, False

    def _bluetooth_power(self, t, watts, turns, turn_time):
        """Cadence comes from two crank counts: turns between them over the time between them."""
        self.power.add(t, watts)
        if turns is None:
            return
        if self._crank is not None:
            turned, took = (turns - self._crank[0]) & 0xffff, (turn_time - self._crank[1]) & 0xffff
            if turned == 0:
                return
            # The meter's clock wraps every 64 s, so the first turn after a long coast gives no cadence.
            if turned <= 20 and took > 0 and t - self._crank[2] < 30_000:
                self.cadence.add(t, min(250, round(turned * 60 * 1024 / took)))
        self._crank = (turns, turn_time, t)

    # ---- rides ----

    def _moving_spans(self):
        """Rule 2. Moving GPS fixes and `nofix` seconds make one span together; pedalling on the trainer makes its own."""
        ends = sorted(t for t, what, _ in self.marks if what == "end")
        events = [(f.t, "gps" if f.speed > MOVING_MS else "still") for f in self.fixes if f.acc < MAX_ACCURACY_M]
        events += [(t, "blind") for t in self.blind]
        trainer = [(t, "trainer") for t in self.trainer.t
                   if (self.power.last(t, 0) or 0) > 0 or (self.cadence.last(t, 0) or 0) > 0]
        spans = []
        for group in (sorted(events), trainer):
            run = []
            for t, kind in group + [(None, None)]:
                # A button pressed while rolling ends the span it stands in.
                parted = run and t is not None and bisect.bisect_right(ends, t) != bisect.bisect_right(ends, run[-1][0])
                if run and (t is None or kind == "still" or t - run[-1][0] >= MAX_FIX_GAP_MS or parted):
                    if run[-1][0] - run[0][0] >= SPAN_MIN_MS:
                        kinds = {k for _, k in run}
                        kind_of_run = "gps" if "gps" in kinds else run[0][1]
                        spans.append(Span(run[0][0], run[-1][0], kind_of_run))
                    run = []
                if t is not None and kind != "still":
                    run.append((t, kind))
        # Cranks turned on a work stand are no ride: a span without any GPS counts only next to one with it.
        seen = [s for s in spans if s.kind != "blind"]
        return sorted(s for s in spans if s.kind != "blind"
                      or any(s.start - o.end < BLIND_JOIN_MS and o.start - s.end < BLIND_JOIN_MS for o in seen))

    def rides(self, as_of_ms):
        """The rides, oldest first. `as_of_ms`: when the logs were copied from the Karoo. A ride is finished when the
        log ends it, when another ride follows, or when two hours had passed since its last movement by then."""
        self.fixes.sort(key=lambda f: f.t)
        rides, cur, ended, joined = [], None, False, False
        events = [(s.start, 1, s) for s in self._moving_spans()] + [(t, 0, (what, stood_since)) for t, what, stood_since in self.marks]
        for t, _, e in sorted(events, key=lambda e: e[:2]):
            if e[0] in ("end", "stale"):
                # "after N min standing" names the last movement of the ride it ends. The app can write it late, when
                # it next wakes and the next ride has begun: then it is not about the ride at hand.
                if cur is not None and (e[0] == "end" or cur.end_ms <= e[1] + 120_000):
                    cur.finished, ended, joined = True, True, False
            elif e[0] == "continue":
                if cur is not None:
                    cur.finished, ended, joined = False, False, True
            else:
                if cur is None or ended or (not joined and e.start - cur.end_ms >= NEW_RIDE_AFTER_MS):
                    if cur is not None:
                        cur.finished = True
                    cur = Ride(self, e.start)
                    rides.append(cur)
                cur.end_ms = max(cur.end_ms, e.end)
                cur.spans.append(e)
                ended = joined = False
        rides = [r for r in rides if any(s.kind != "blind" for s in r.spans)]
        for r in rides:
            r.finished = r.finished or max(as_of_ms, self.last_ms) - r.end_ms >= NEW_RIDE_AFTER_MS
        return rides

    # ---- height ----

    def _pressure_height(self, t):
        near = self.baro.between(t - 2500, t + 2500)
        return sum(near) / len(near) if near else None

    def _height_offset(self, start, end):
        """What to add to the pressure height of this ride. The barometer knows differences well and the absolute
        height not at all; that comes from the route, if one was chosen, or else from the GPS in its first minute."""
        for t, metres in self.calibrations:
            raw = self._pressure_height(t)
            if start - 600_000 <= t <= end and raw is not None:
                return metres - raw
        good = [f for f in self._fixes_between(start, end) if f.acc < 8]
        good = [(f, self._pressure_height(f.t)) for f in good if f.t - good[0].t <= 60_000]
        return statistics.median([f.alt + self.sea_level_offset_m - raw for f, raw in good if raw is not None] or [0.0])

    def _fixes_between(self, a, b):
        times = [f.t for f in self.fixes]
        return self.fixes[bisect.bisect_left(times, a):bisect.bisect_right(times, b)]


class Ride:
    """One ride: from its first movement to its last."""

    def __init__(self, logs, start_ms):
        self.logs, self.start_ms, self.end_ms = logs, start_ms, start_ms
        self.spans, self.finished = [], False
        self._samples = None

    @property
    def id(self):
        """The ride's name: its start in UTC. It does not change when more of the ride arrives."""
        return datetime.datetime.fromtimestamp(self.start_ms / 1000, datetime.timezone.utc).strftime("%Y%m%d-%H%M%SZ")

    @property
    def indoor(self):
        return all(s.kind == "trainer" for s in self.spans)

    def samples(self):
        """One sample a second from start to end. No position is given where the GPS had no usable fix."""
        if self._samples is None:
            self._samples = self._indoor_samples() if self.indoor else self._outdoor_samples()
        return self._samples

    def _outdoor_samples(self):
        g = self.logs
        times = [f.t for f in g.fixes]
        offset = g._height_offset(self.start_ms, self.end_ms)
        i = bisect.bisect_right(times, self.start_ms) - 1
        dist0 = g.fixes[i].dist if i >= 0 else 0.0
        out = []
        for t in range(self.start_ms, self.end_ms + 1000, 1000):
            i = bisect.bisect_right(times, t) - 1
            fix = g.fixes[i] if i >= 0 else None
            fresh = fix is not None and t - fix.t <= MAX_FIX_GAP_MS
            placed = fresh and fix.acc < MAX_ACCURACY_M
            b = bisect.bisect_right(g.blind, t)
            blind = b > 0 and g.blind[b - 1] > t - 1000
            power = g.power.last(t, POWER_HOLD_MS)
            if power is None and g.power.last(t, POWER_GONE_MS) is not None:
                power = 0                # the meter is there and silent: the cranks stand still
            height = g._pressure_height(t)
            speed = fix.speed if fresh else 0.0
            out.append(Sample(t, fix.lat if placed else None, fix.lon if placed else None,
                              None if height is None else height + offset, (fix.dist if fix else 0.0) - dist0, speed,
                              speed > MOVING_MS or blind, g.hr.last(t, HR_HOLD_MS), power, self._cadence(t)))
        return out

    def _indoor_samples(self):
        """On the trainer: no position, no height. The speed is the trainer's own, and the cranks say what is riding."""
        g, out, dist = self.logs, [], 0.0
        for t in range(self.start_ms, self.end_ms + 1000, 1000):
            power, speed = g.power.last(t, POWER_HOLD_MS) or 0, g.trainer.last(t, POWER_HOLD_MS) or 0.0
            cadence = self._cadence(t) or 0
            moving = power > 0 or cadence > 0
            dist += speed if moving else 0.0
            out.append(Sample(t, None, None, None, dist, speed, moving, g.hr.last(t, HR_HOLD_MS), power, cadence))
        return out

    def _cadence(self, t):
        g = self.logs
        near = bisect.bisect_left(g.cadence.t, self.start_ms) < bisect.bisect_right(g.cadence.t, self.end_ms)
        return (g.cadence.last(t, CADENCE_HOLD_MS) or 0) if near else None     # None: no cadence on this ride at all

    def totals(self):
        ss = self.samples()
        moving = [s for s in ss if s.moving]
        ascent, ref = 0.0, None
        for s in ss:
            if s.alt is None:
                continue
            if ref is None or not s.moving or ref - s.alt >= ASCENT_STEP_M:
                ref = s.alt
            elif s.alt - ref >= ASCENT_STEP_M:
                ascent, ref = ascent + s.alt - ref, s.alt
        watts = [s.power for s in moving if s.power is not None]
        # Normalized power: the fourth-power mean of the 30-second averages.
        thirty = [sum(watts[i - 30:i]) / 30 for i in range(30, len(watts) + 1)]
        hr = [s.hr for s in ss if s.hr]
        return {"duration_s": (self.end_ms - self.start_ms) // 1000, "moving_s": len(moving), "distance_m": ss[-1].dist,
                "ascent_m": ascent, "max_speed_ms": max(s.speed for s in ss),
                "avg_power_w": sum(watts) / len(watts) if watts else None,
                "np_w": (sum(w ** 4 for w in thirty) / len(thirty)) ** 0.25 if thirty else None,
                "avg_hr": sum(hr) / len(hr) if hr else None, "max_hr": max(hr) if hr else None}


def load(directory, sea_level_offset_m=0.0):
    """(Logs, rides oldest first) of every log in the directory. The files' dates say when they were copied."""
    logs = Logs(sea_level_offset_m)
    names = sorted(n for n in os.listdir(directory) if NAME_RE.match(n)) if os.path.isdir(directory) else []
    for n in names:
        logs.read(os.path.join(directory, n))
    as_of = max((os.path.getmtime(os.path.join(directory, n)) * 1000 for n in names), default=0)
    return logs, logs.rides(as_of)
