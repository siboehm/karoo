#!/usr/bin/env python3
"""Turns a GPX file into a route the app can follow.

    python3 tools/mapdata/build_route.py ride.gpx                  writes ride.json beside it
    python3 tools/mapdata/build_route.py ride.gpx --cues           with turn cues (downloads map data the first time)
    python3 tools/mapdata/build_route.py ride.gpx --name "Sunday loop" -o loop.json

Then, with the Karoo on the cable:  ./dev route ride.json

The GPX may be a recorded track or a planned route, from any site or program that exports one. It needs elevations
for the climb page; without them the route works and is flat. Python 3.9+, standard library only.
"""
import argparse
import json
import math
import os
import sys
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

MIN_STEP_M = 10.0        # points closer than this to the last one are left out
MAX_STEP_M = 20.0        # longer gaps are filled in: the app finds the rider's place by the nearest point
MAX_POINTS = 60_000


def metres(a, b):
    la1, lo1, la2, lo2 = map(math.radians, (a[0], a[1], b[0], b[1]))
    h = math.sin((la2 - la1) / 2) ** 2 + math.cos(la1) * math.cos(la2) * math.sin((lo2 - lo1) / 2) ** 2
    return 2 * 6371008.8 * math.asin(min(1.0, math.sqrt(h)))


def read_gpx(path):
    """(name or None, [(lat, lon, ele or None), ...]): the tracks in the file one after the other, or else its route."""
    root = ET.parse(path).getroot()
    tag = lambda e: e.tag.rsplit("}", 1)[-1]
    name, points = None, {"trkpt": [], "rtept": []}
    for e in root.iter():
        if tag(e) in points:
            ele = next((c.text for c in e if tag(c) == "ele"), None)
            points[tag(e)].append((float(e.get("lat")), float(e.get("lon")), float(ele) if ele and ele.strip() else None))
        elif tag(e) in ("trk", "rte", "metadata") and name is None:
            name = next((c.text.strip() for c in e if tag(c) == "name" and c.text and c.text.strip()), None)
    return name, points["trkpt"] or points["rtept"]


def fill_elevations(points):
    """Points without an elevation get one in a straight line between their neighbours. False: there was none at all."""
    known = [i for i, p in enumerate(points) if p[2] is not None]
    if not known:
        return [(la, lo, 0.0) for la, lo, _ in points], False
    out, k = [], 0
    for i, (la, lo, ele) in enumerate(points):
        while k + 1 < len(known) and known[k + 1] <= i:
            k += 1
        a, b = known[k], known[min(k + 1, len(known) - 1)]
        if ele is None:
            w = 0.0 if a == b or i < a else (i - a) / (b - a)
            ele = points[a][2] + (points[b][2] - points[a][2]) * w
        out.append((la, lo, ele))
    return out, True


def build(points):
    """-> [[lat, lon, ele_m, dist_m], ...] with a point every 10 to 20 m."""
    out, dist = [], 0.0
    for i, p in enumerate(points):
        if not out:
            out.append([p[0], p[1], p[2], 0.0])
            continue
        q = out[-1]
        step = metres(q, p)
        if step < MIN_STEP_M and i < len(points) - 1 or step < 0.5:
            continue
        pieces = math.ceil(step / MAX_STEP_M)
        for k in range(1, pieces + 1):
            w = k / pieces
            out.append([q[0] + (p[0] - q[0]) * w, q[1] + (p[1] - q[1]) * w, q[2] + (p[2] - q[2]) * w, dist + step * w])
        dist += step
    return [[round(a, 6), round(b, 6), round(c, 1), round(d, 1)] for a, b, c, d in out]


def ascent(points, step=2.0):
    """Climbing counted in steps of 2 m, so that jitter in the elevations does not add up."""
    up, ref = 0.0, points[0][2]
    for p in points:
        if p[2] > ref + step:
            up, ref = up + p[2] - ref, p[2]
        elif p[2] < ref - step:
            ref = p[2]
    return up


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("gpx")
    ap.add_argument("-o", "--out", help="the route file to write (default: the GPX file's name with .json)")
    ap.add_argument("--name", help="what the Karoo calls it (default: the name in the GPX, or the file's)")
    ap.add_argument("--cues", action="store_true", help="work out the turns from OpenStreetMap data")
    ap.add_argument("--offline", action="store_true", help="with --cues: use only map data downloaded before")
    a = ap.parse_args(argv)
    try:
        name, points = read_gpx(a.gpx)
    except (OSError, ValueError, TypeError, ET.ParseError) as e:
        sys.exit("%s cannot be read as GPX: %s" % (a.gpx, e))
    stem = os.path.splitext(os.path.basename(a.gpx))[0]
    points, has_ele = fill_elevations(points)
    points = build(points)
    if not 2 <= len(points) <= MAX_POINTS:
        sys.exit("%s: %d usable points; a route has 2 to %d" % (a.gpx, len(points), MAX_POINTS))
    route = {"name": (a.name or name or stem)[:80], "points": points}
    print("%s: %.1f km, %.0f m up, %d points" % (route["name"], points[-1][3] / 1000, ascent(points), len(points)))
    if not has_ele:
        print("no elevations in this file: the Karoo will show no climbs")
    if a.cues:
        import cues
        import osm
        need = osm.missing(osm.tiles_for(points))
        if need and a.offline:
            sys.exit("%d map tiles are not in cache/; run once without --offline" % len(need))
        if need:
            print("downloading %d map tiles from OpenStreetMap" % len(need))
        for tile in need:
            osm.fetch(tile)
        route["cues"], notes = cues.cues_for(points)
        for index, kind, way, dist in route["cues"]:
            print("  %6.2f km  %-3s %s" % (dist / 1000, kind, way))
        for note in notes:
            print("  " + note)
    out = a.out or os.path.join(os.path.dirname(a.gpx), stem + ".json")
    with open(out, "w", encoding="utf-8") as f:
        json.dump(route, f, separators=(",", ":"), ensure_ascii=False)
    print("wrote " + out)


if __name__ == "__main__":
    main()
