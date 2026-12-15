"""Checks the protocol notes in docs/varia-rearvue-820.md against a ride log: `python3 tools/radar/validate.py ride.log`.

Prints plain tables: frames and scans, tracks, overtakes, the alerts the app sounded.
"""
import bisect
import collections
import statistics
import sys
import time

import radar


def hms(t):
    return time.strftime("%H:%M:%S", time.localtime(t / 1000))


def quantiles(v):
    if not v:
        return "none"
    v = sorted(v)
    q = lambda p: v[min(len(v) - 1, int(p * len(v)))]
    return "min %.1f  p10 %.1f  median %.1f  p90 %.1f  max %.1f  (n=%d)" % (v[0], q(0.1), q(0.5), q(0.9), v[-1], len(v))


def hist(values, edges, fmt="%g"):
    c = collections.Counter(bisect.bisect_right(edges, v) for v in values)
    labels = ["< " + fmt % edges[0]] + [fmt % a + " to " + fmt % b for a, b in zip(edges, edges[1:])] + [">= " + fmt % edges[-1]]
    return "  ".join("%s: %d" % (labels[i], c.get(i, 0)) for i in range(len(labels)))


def main(argv):
    if len(argv) != 2:
        print("usage: validate.py <ride log>")
        return 2
    ride = radar.read(argv[1])
    sc, trs, results = radar.analyse(ride)
    times = [f.t for f in ride.fixes]
    events = [e for _, _, e in results if e]
    if len(sc) < 2 or not trs:
        print("no vehicles in this log")
        return 1

    print("== frames ==")
    kinds = collections.Counter(f.kind for _, f in ride.frames)
    print("notifications logged: %d  (target parts %d, status records %d, not decodable %d)" % (len(ride.frames), kinds["targets"], kinds["status"], ride.undecoded))
    print("link: " + ", ".join("%s %s" % (hms(t), s) for t, s in ride.link))
    print("scans (target lists put together): %d; parts per scan: %s" % (len(sc), dict(sorted(collections.Counter(s.parts for s in sc).items()))))
    n = collections.Counter(min(len(s.targets), 5) for s in sc)
    print("targets per logged scan: " + "  ".join("%s: %d (%.0f%%)" % ("5+" if k == 5 else k, n[k], 100.0 * n[k] / len(sc)) for k in sorted(n)))
    steps = collections.Counter()
    runs, run = [], [sc[0].t, sc[0].t, 1]
    for a, b in zip(sc, sc[1:]):
        if b.t - a.t > 1500:
            runs.append(run); run = [b.t, b.t, 0]
        else:
            steps[(b.seq - a.seq) % radar.SEQ_MOD] += 1
        run[1] = b.t; run[2] += 1
    runs.append(run)
    busy = sum(r[1] - r[0] for r in runs) / 1000.0
    print("stretches with targets: %d, %.0f s in all; scans per second in them: %.1f" % (len(runs), busy, sum(r[2] for r in runs) / max(busy, 0.001)))
    lost = sum((k - 1) * v for k, v in steps.items() if k > 1)
    print("scan numbers inside stretches: consecutive %d times, skipped %d times (%d scans missing, %.2f%%)" % (steps[1], sum(v for k, v in steps.items() if k > 1), lost, 100.0 * lost / (lost + len(sc))))
    gaps = sorted(((b.t - a.t) / 1000.0 for a, b in zip(sc, sc[1:]) if b.t - a.t <= 1500), reverse=True)
    if gaps:
        print("time between scans inside stretches: median %.0f ms, p99 %.0f ms, longest %.0f ms" % (1000 * gaps[len(gaps) // 2], 1000 * gaps[len(gaps) // 100], 1000 * gaps[0]))
    status = [(t, f.own_speed) for t, f in ride.frames if f.kind == "status" and f.own_speed is not None]
    up = [t for t, s in ride.link if s == "up"]; down = [t for t, s in ride.link if s == "down"]
    linked_s = sum((min([d for d in down if d > u] or [ride.frames[-1][0]]) - u) for u in up) / 1000.0
    moving = [f for f in ride.fixes if f.speed > 1.0 and f.acc < 20 and any(u <= f.t <= min([d for d in down if d > u] or [f.t]) for u in up)]
    covered = sum(1 for f in moving if any(abs(t - f.t) <= 2500 for t, _ in status[bisect.bisect_left([s[0] for s in status], f.t - 2500):bisect.bisect_left([s[0] for s in status], f.t + 2500) + 1]))
    print("link up %.0f s; status records %d; moving seconds with the link up: %d, of them with a status record within 2.5 s: %d (%.1f%%)" % (linked_s, len(status), len(moving), covered, 100.0 * covered / max(1, len(moving))))
    pairs = []
    for t, own in status:
        at = radar.position(ride.fixes, times, t)
        if at:
            pairs.append(own - at[2])
    if pairs:
        print("status record's own speed minus GPS speed, m/s: mean %.2f, median %.2f, sd %.2f (n=%d)" % (statistics.mean(pairs), statistics.median(pairs), statistics.pstdev(pairs), len(pairs)))
    sec = collections.Counter()
    for s in sc:
        sec[s.t // 1000] = max(sec[s.t // 1000], len(s.targets))
    ms = [f.t // 1000 for f in moving]
    c = collections.Counter(min(sec.get(x, 0), 3) for x in ms)
    print("moving seconds by most targets in a scan: " + "  ".join("%s: %d (%.0f%%)" % ("3+" if k == 3 else k, c[k], 100.0 * c[k] / max(1, len(ms))) for k in sorted(c)))

    print("\n== tracks ==")
    ids = collections.Counter(tr.id for tr in trs)
    print("tracks: %d on %d ids (an id used for up to %d tracks)" % (len(trs), len(ids), max(ids.values())))
    ends = collections.Counter(e for _, e, _ in results)
    print("endings: " + "  ".join("%s %d" % (k, ends[k]) for k in radar.ENDINGS if ends[k]))
    ev = collections.Counter(e.evidence for e in events)
    print("overtakes by evidence: " + "  ".join("%s %d" % kv for kv in sorted(ev.items())))
    real = [tr for tr, e, _ in results if e != "flicker"]
    print("scans per track (not flickers): " + quantiles([len(tr.t) for tr in real]))
    print("seconds per track (not flickers): " + quantiles([tr.duration_s for tr in real]))
    print("tracks with a step in distance their speed does not explain: %d of %d; split by the tracker for a jump or a gap: %d ids reused" % (sum(1 for tr in trs if tr.jumps), len(trs), sum(1 for v in ids.values() if v > 1)))
    # the stream's own speed against the change of distance
    ratios = []
    for tr, e, _ in results:
        if e == "flicker" or tr.duration_s < 3:
            continue
        k = [i for i in range(len(tr.t)) if tr.y[i] > 5]
        if len(k) < 20:
            continue
        ts = [tr.t[i] / 1000.0 for i in k]; ys = [tr.y[i] for i in k]
        mt, my = statistics.mean(ts), statistics.mean(ys)
        den = sum((a - mt) ** 2 for a in ts)
        if den <= 0:
            continue
        slope = sum((a - mt) * (b - my) for a, b in zip(ts, ys)) / den
        mean_vy = statistics.mean(tr.vy[i] for i in k)
        if abs(mean_vy) >= 2:
            ratios.append(slope / mean_vy)
    print("change of y per second divided by the reported vy, tracks with |vy| >= 2 m/s: " + quantiles(ratios))
    print("vy values are all multiples of 0.5: %s; range %.1f to %.1f m/s" % (all(abs(v * 2 - round(v * 2)) < 1e-9 for tr in trs for v in tr.vy), min(min(tr.vy) for tr in trs), max(max(tr.vy) for tr in trs)))
    print("last distance of tracks that ended behind the bike: " + hist([tr.y[-1] for tr, e, _ in results if e in ("fell_back", "lost_closing", "following")], [3, 10, 20, 40, 80, 120]))
    print("size templates (length x width, m) by track: %s" % dict(collections.Counter(tr.size.most_common(1)[0][0] if tr.size else None for tr in real).most_common()))
    print("class by track: %s" % dict(collections.Counter(tr.cls.most_common(1)[0][0] for tr in real).most_common()))
    print("class and template together: %s" % dict(collections.Counter((tr.cls.most_common(1)[0][0], tr.size.most_common(1)[0][0] if tr.size else None) for tr in real).most_common()))

    print("\n== overtakes ==")
    print("closing speed, km/h: " + quantiles([e.closing_ms * 3.6 for e in events]))
    print("closing speed, km/h: " + hist([e.closing_ms * 3.6 for e in events], [10, 20, 30, 40, 60]))
    print("vehicle speed over ground, km/h: " + quantiles([e.vehicle_ms * 3.6 for e in events]))
    print("rider speed at the pass, km/h: " + quantiles([e.rider_ms * 3.6 for e in events]))
    print("first seen at, m: " + quantiles([e.first_y_m for e in events]))
    print("first seen at, m: " + hist([e.first_y_m for e in events], [10, 25, 50, 100, 150]))
    print("tracked for, s: " + quantiles([e.tracked_s for e in events]))
    print("lateral offset x at the pass, m (negative: to the left): " + quantiles([e.x_m for e in events]))
    print("lateral offset x at the pass, m: " + hist([e.x_m for e in events], [-5, -4, -3, -2, -1, 0, 1]))
    print("template of the passing vehicle: %s" % dict(collections.Counter((e.length_m, e.width_m) for e in events).most_common()))

    print("\n== the alerts the app sounded ==")
    hit = 0
    for a in ride.alerts:
        near = [(tr, e) for tr, e, _ in results if abs(tr.first_t - a) <= 1500]
        later = [(tr, e) for tr, e, _ in results if tr.first_t - 1500 <= a <= tr.last_t]
        hit += bool(near)
        print("%s  track begins within 1.5 s: %s  %s" % (hms(a), "yes" if near else "NO", ", ".join("id %d -> %s" % (tr.id, e) for tr, e in (near or later))))
    print("alerts with a track beginning at that moment: %d of %d" % (hit, len(ride.alerts)))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
