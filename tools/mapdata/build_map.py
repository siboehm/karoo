#!/usr/bin/env python3
"""Writes app/src/main/assets/ways.bin: a small vector map of one area, built into the app.

    ./build_map.py SOUTH WEST NORTH EAST        degrees, e.g. 33.25 -117.0 33.4 -116.75

You do not need this on a Karoo that has its own offline maps: the app reads those. It is for an emulator, for the
screenshots, or for a Karoo without maps. Keep the area small, some 30 km across; the whole map is held in memory.
The format is in README.md. Map data (c) OpenStreetMap contributors, ODbL.
"""
import math
import os
import struct
import sys

import osm
from osm import classify

OUT = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../app/src/main/assets/ways.bin"))
CLS_NAMES = ["motorway/trunk", "primary/secondary", "minor road", "service", "track",
             "path (bike ok)", "foot only", "waterway", "coast/water"]
MAX_CHUNK = 512


def fetch(bbox):
    ways, rel_water, nodes = {}, {}, {}
    for tile in sorted(osm.tiles_in(*bbox)):
        b = osm.box(tile)
        osm.fetch(tile)
        osm.fetch(tile, "water", """[out:json][timeout:180];
relation["natural"="water"](%s);
way(r:"outer");
out tags geom qt;""" % b)
        osm.fetch(tile, "labels", """[out:json][timeout:120];
(node["place"]["name"](%s);
 node["natural"="peak"]["name"](%s);
);
out;""" % (b, b))
        for into, kind in ((ways, "ways"), (rel_water, "water"), (nodes, "labels")):
            into.update((el["id"], el) for el in osm.elements(tile, kind))
    return ways, rel_water, nodes


def dp(pts, tol_m, mid_lat):
    """Douglas-Peucker on (lat, lon) degrees, tolerance in metres. Iterative."""
    if len(pts) < 3:
        return pts
    kx = 111320.0 * math.cos(math.radians(mid_lat))
    ky = 110574.0
    xy = [(lo * kx, la * ky) for la, lo in pts]
    keep = [False] * len(pts)
    keep[0] = keep[-1] = True
    stack = [(0, len(pts) - 1)]
    while stack:
        a, b = stack.pop()
        if b <= a + 1:
            continue
        ax, ay = xy[a]; bx, by = xy[b]
        dx, dy = bx - ax, by - ay
        L2 = dx * dx + dy * dy
        best, bi = -1.0, -1
        for i in range(a + 1, b):
            px, py = xy[i]
            if L2 == 0:
                d = math.hypot(px - ax, py - ay)
            else:
                t = max(0.0, min(1.0, ((px - ax) * dx + (py - ay) * dy) / L2))
                d = math.hypot(px - ax - t * dx, py - ay - t * dy)
            if d > best:
                best, bi = d, i
        if best > tol_m:
            keep[bi] = True
            stack.append((a, bi)); stack.append((bi, b))
    return [p for p, k in zip(pts, keep) if k]


def parse_ele(v):
    if not v:
        return -1
    v = v.strip().lower().replace(",", ".")
    try:
        if v.endswith("ft"):
            return round(float(v[:-2]) * 0.3048)
        return round(float(v.rstrip("m ").strip()))
    except ValueError:
        return -1


def main(argv=None, out=OUT):
    try:
        bbox = s, w, n, e = [float(x) for x in (sys.argv[1:] if argv is None else argv)]
    except ValueError:
        sys.exit(__doc__)
    if not (s < n and w < e and (n - s) * (e - w) <= 0.25):
        sys.exit("the area must be south west north east, and no larger than half a degree square")
    ways, rel_water, nodes = fetch(bbox)
    names, name_idx = [], {}
    out_ways, counts, pts_in, pts_out = [], [0] * 9, 0, 0
    skipped = 0

    def add(el, cls, flags):
        nonlocal pts_in, pts_out
        geom = [(g["lat"], g["lon"]) for g in el.get("geometry", []) if g]
        if len(geom) < 2:
            return
        t = el.get("tags", {})
        name = t.get("name") or (t.get("ref") if cls <= 1 else None)
        ni = -1
        if name:
            nb = name.encode()[:65535]
            if nb not in name_idx:
                name_idx[nb] = len(names); names.append(nb)
            ni = name_idx[nb]
        simp = dp(geom, 3.0 if cls <= 3 else 2.0, (s + n) / 2)
        q = [(round(la * 1e6), round(lo * 1e6)) for la, lo in simp]
        q = [p for i, p in enumerate(q) if i == 0 or p != q[i - 1]]
        if len(q) < 2:
            return
        pts_in += len(geom); pts_out += len(q)
        i = 0
        while i < len(q) - 1:
            chunk = q[i:i + MAX_CHUNK]
            out_ways.append((cls, flags, ni, chunk))
            counts[cls] += 1
            i += MAX_CHUNK - 1  # chunks share the joining point

    for wid in sorted(ways):
        el = ways[wid]
        c = classify(el.get("tags", {}))
        if c is None:
            skipped += 1
            continue
        add(el, *c)
    for wid in sorted(rel_water):
        if wid in ways and classify(ways[wid].get("tags", {})) is not None:
            continue  # already drawn
        add(rel_water[wid], 8, 0)

    labels = []
    for nid in sorted(nodes):
        el = nodes[nid]; t = el.get("tags", {})
        if t.get("natural") == "peak":
            kind = 0
        elif t.get("place") in ("town", "city", "village"):
            kind = 1
        elif t.get("place") in ("suburb", "neighbourhood", "locality", "hamlet"):
            kind = 2
        else:
            continue
        if not (s <= el["lat"] <= n and w <= el["lon"] <= e):
            continue
        labels.append((kind, round(el["lat"] * 1e6), round(el["lon"] * 1e6),
                       parse_ele(t.get("ele")) if kind == 0 else -1, t["name"].encode()[:65535]))

    # draw order: big classes last is the reader's business; keep file ordered by class for convenience
    out_ways.sort(key=lambda w: -w[0])
    buf = bytearray(b"SMAP1")
    buf += struct.pack("<i", len(names))
    for nb in names:
        buf += struct.pack("<H", len(nb)) + nb
    buf += struct.pack("<i", len(out_ways))
    for cls, flags, ni, chunk in out_ways:
        buf += struct.pack("<BBiH", cls, flags, ni, len(chunk))
        buf += struct.pack("<%di" % (2 * len(chunk)), *[v for p in chunk for v in p])
    buf += struct.pack("<i", len(labels))
    for kind, la, lo, ele, nb in labels:
        buf += struct.pack("<BiiiH", kind, la, lo, ele, len(nb)) + nb
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, "wb") as f:
        f.write(buf)

    print(f"OSM ways fetched {len(ways)} (+{len(rel_water)} water-relation outers), skipped {skipped}")
    for i, c in enumerate(counts):
        print(f"  cls {i} {CLS_NAMES[i]:18s} {c:6d} ways")
    print(f"  total {len(out_ways)} ways, {pts_out} points (from {pts_in} before simplification), "
          f"{len(names)} names, {len(labels)} labels "
          f"(peaks {sum(l[0] == 0 for l in labels)}, towns {sum(l[0] == 1 for l in labels)}, "
          f"other {sum(l[0] == 2 for l in labels)})")
    print(f"{out}: {len(buf)} bytes ({len(buf) / 1e6:.2f} MB)")


if __name__ == "__main__":
    main()
