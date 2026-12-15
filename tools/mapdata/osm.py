"""OpenStreetMap data for a stretch of country, from the Overpass servers, kept in cache/.

The country is cut into a fixed grid of tiles. A request names a tile, never a route or where it starts; each tile is
asked for once and then read from cache/. Delete the folder to get fresh data.

Map data (c) OpenStreetMap contributors, ODbL (https://www.openstreetmap.org/copyright).
"""
import json
import math
import os
import time
import urllib.error
import urllib.parse
import urllib.request

CACHE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "cache")
DLAT, DLON = 0.05, 0.1           # degrees; about 5.5 km by 7 to 9 km
EDGE = 0.001                     # degrees (about 100 m): a point this close to a tile's edge needs the next tile as well
ENDPOINTS = ["https://overpass-api.de/api/interpreter", "https://overpass.kumi.systems/api/interpreter"]
USER_AGENT = "offline-map-builder/0.1"
PAUSE_S = 3                      # between requests: the servers are free and shared

UNPAVED = {"dirt", "gravel", "ground", "unpaved", "earth", "compacted", "fine_gravel",
           "sand", "grass", "mud", "rock", "pebblestone", "woodchips"}
BIKE_YES = {"yes", "designated", "permissive"}
SKIP_HIGHWAY = {"proposed", "construction", "abandoned", "razed", "disused", "planned"}


def cell(lat, lon):
    return math.floor(round(lat / DLAT, 9)), math.floor(round(lon / DLON, 9))


def tiles_for(points):
    """The tiles a line of [lat, lon, ...] points needs."""
    return {cell(p[0] + a, p[1] + b) for p in points for a in (-EDGE, EDGE) for b in (-EDGE, EDGE)}


def tiles_in(south, west, north, east):
    (r0, c0), (r1, c1) = cell(south, west), cell(north, east)
    return {(r, c) for r in range(r0, r1 + 1) for c in range(c0, c1 + 1)}


def box(tile):
    r, c = tile
    return "%.5f,%.5f,%.5f,%.5f" % (r * DLAT, c * DLON, (r + 1) * DLAT, (c + 1) * DLON)


def ways_query(tile):
    return """[out:json][timeout:180][maxsize:536870912];
(way["highway"]({0});
 way["waterway"~"^(stream|river)$"]({0});
 way["natural"~"^(coastline|water)$"]({0});
);
out tags geom qt;""".format(box(tile))


def path(tile, kind="ways"):
    return os.path.join(CACHE, "%s_%d_%d.json" % ((kind,) + tuple(tile)))


def missing(tiles):
    return sorted(t for t in tiles if not os.path.exists(path(t)))


def elements(tile, kind="ways"):
    with open(path(tile, kind), encoding="utf-8") as f:
        return json.load(f)["elements"]


def fetch(tile, kind="ways", query=None):
    """Downloads one tile into cache/, unless it is there. Gives up after five tries."""
    target = path(tile, kind)
    if os.path.exists(target):
        return
    os.makedirs(CACHE, exist_ok=True)
    body = urllib.parse.urlencode({"data": query or ways_query(tile)}).encode()
    for attempt in range(5):
        url = ENDPOINTS[attempt % len(ENDPOINTS)]
        try:
            request = urllib.request.Request(url, data=body, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(request, timeout=240) as r:
                raw = r.read()
            data = json.loads(raw)
            if "error" in data.get("remark", "").lower():      # a timeout on the server comes as a normal answer
                raise ValueError(data["remark"])
            with open(target + ".part", "wb") as f:
                f.write(raw)
            os.replace(target + ".part", target)
            print("  map tile %s: %.1f MB" % (os.path.basename(target), len(raw) / 1e6), flush=True)
            time.sleep(PAUSE_S)
            return
        except (OSError, ValueError) as e:
            print("  map tile %s: %s failed (%s)" % (os.path.basename(target), url, e), flush=True)
            if attempt < 4:
                time.sleep(15 * 2 ** attempt)
    raise SystemExit("OpenStreetMap data could not be downloaded; try again later, or leave out --cues")


def classify(t):
    """-> (cls, flags) or None."""
    bike = t.get("bicycle")
    flags = (1 if bike in BIKE_YES else 0) | (2 if bike == "no" else 0)
    hw = t.get("highway")
    if hw:
        if hw in SKIP_HIGHWAY:
            return None
        base = hw[:-5] if hw.endswith("_link") else hw
        if base in ("motorway", "trunk"):
            cls = 0
        elif base in ("primary", "secondary"):
            cls = 1
        elif base in ("tertiary", "unclassified", "residential", "living_street", "road"):
            cls = 2
        elif hw == "service":
            cls = 3
        elif hw == "track":
            cls = 4
        elif hw in ("path", "cycleway", "bridleway"):
            cls = 6 if bike == "no" else 5
        elif hw in ("footway", "steps", "pedestrian"):
            cls = 6
        else:
            return None  # platform, corridor, rest_area, bus_stop, elevator, ...
        if cls > 2 and t.get("access") in ("private", "no"):
            # access=no + bicycle/foot=yes is how some gated fire roads are tagged: keep those
            if bike not in BIKE_YES and t.get("foot") not in BIKE_YES:
                return None
        surf = t.get("surface")
        if surf in UNPAVED or (surf is None and hw in ("track", "path")):
            flags |= 4
        return cls, flags
    if t.get("waterway") in ("stream", "river"):
        return 7, 0
    if t.get("natural") in ("coastline", "water"):
        return 8, 0
    return None
