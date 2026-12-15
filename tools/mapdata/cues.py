"""Turn cues for a route: where the rider has to choose, and which way.

    cues_for(points)      points: [[lat, lon, ele_m, dist_m], ...]; the map tiles must be in cache/ (osm.py)

The aim is to announce every turn one could miss and no turn that is obvious, such as a bend in the only road. How it
decides is in README.md. Map data (c) OpenStreetMap contributors, ODbL.
"""
import heapq
import math

import osm

# ---- thresholds (every number is a judgment, see README.md) ----
MATCH_RADIUS = 30.0      # m, candidate way segments around a route point
OFF_NET = 15.0           # m; 3+ consecutive points farther than this from every way = not on the network
FOOT_ONLY_IF = 15.0      # m, foot-only ways are candidates only if no rideable way is this close
SIGMA, BETA = 6.0, 4.0   # m, map-matching: GPS noise / tolerated along-track mismatch
SWITCH_PEN, JUMP_PEN = 1.0, 8.0
LEG = 30.0               # m, bearing is measured over this much route (and way) before/after a junction
T_STRAIGHT, T_SLIGHT, T_TURN = 25.0, 60.0, 135.0
OBVIOUS = 60.0           # deg, see "obvious continuation" in find_cues
FORK = 25.0              # deg, another way leaving this close to straight ahead makes "straight" ambiguous
MERGE = 40.0             # m, cues closer than this are merged (the sharper is kept)
JITTER = 50.0            # m, node passed again within this route distance = GPS jitter, not a new pass
FOOT, SERVICE = 6, 3
RANK = {"S": 0, "SL": 1, "SR": 1, "L": 2, "R": 2, "UL": 3, "UR": 3}

KY = 110574.0             # metres in a degree of latitude
KX = 111320.0             # ... and of longitude, set for each route by cues_for


def xy(lat, lon):
    return lon * KX, lat * KY


def bearing(a, b):
    """Compass bearing in degrees from xy point a to xy point b."""
    return math.degrees(math.atan2(b[0] - a[0], b[1] - a[1])) % 360.0


def angdiff(a, b):
    """Signed a - b in (-180, 180]; positive = a is clockwise (right) of b."""
    d = (a - b) % 360.0
    return d - 360.0 if d > 180.0 else d


# ---------------------------------------------------------------- OSM network

class Way:
    __slots__ = ("id", "cls", "tags", "nodes", "pts", "cum", "pos")

    def __init__(self, el, cls):
        self.id, self.cls, self.tags = el["id"], cls, el.get("tags", {})
        # Node ids are not in the cache ("out tags geom"). Coordinates are the unrounded OSM node
        # coordinates, so two ways sharing a node have an identical (lat, lon) pair there: that pair
        # is used as the node key.
        self.nodes = [(g["lat"], g["lon"]) for g in el["geometry"] if g]
        self.pts = [xy(*n) for n in self.nodes]
        self.cum = [0.0]
        for a, b in zip(self.pts, self.pts[1:]):
            self.cum.append(self.cum[-1] + math.hypot(b[0] - a[0], b[1] - a[1]))
        self.pos = {}
        for k, n in enumerate(self.nodes):
            self.pos.setdefault(n, self.cum[k])

    @property
    def name(self):
        return self.tags.get("name") or self.tags.get("ref") or ""

    @property
    def hw(self):
        return self.tags.get("highway", "?")


class Net:
    def __init__(self, els):
        """`els`: Overpass elements with "out tags geom"."""
        self.ways, self.adj, self.grid = {}, {}, {}
        for el in els:
            c = osm.classify(el.get("tags", {}))
            if c is not None and c[0] <= FOOT:
                w = Way(el, c[0])
                if len(w.nodes) >= 2:
                    self.ways[w.id] = w
        for w in self.ways.values():
            for k in range(len(w.nodes) - 1):
                a, b = w.nodes[k], w.nodes[k + 1]
                if a == b:
                    continue
                self.adj.setdefault(a, []).append((b, w.id))
                self.adj.setdefault(b, []).append((a, w.id))
                (x0, y0), (x1, y1) = w.pts[k], w.pts[k + 1]
                for gx in range(int(min(x0, x1) // 50) - 1, int(max(x0, x1) // 50) + 2):
                    for gy in range(int(min(y0, y1) // 50) - 1, int(max(y0, y1) // 50) + 2):
                        self.grid.setdefault((gx, gy), []).append((w.id, k))
        self._shared = {}

    def near(self, p, radius):
        """-> [(dist, wayid, seg, pos_along_way, projected xy)]"""
        out = []
        for wid, k in self.grid.get((int(p[0] // 50), int(p[1] // 50)), ()):
            w = self.ways[wid]
            (ax, ay), (bx, by) = w.pts[k], w.pts[k + 1]
            dx, dy = bx - ax, by - ay
            L2 = dx * dx + dy * dy
            t = 0.0 if L2 == 0 else max(0.0, min(1.0, ((p[0] - ax) * dx + (p[1] - ay) * dy) / L2))
            q = (ax + t * dx, ay + t * dy)
            d = math.hypot(p[0] - q[0], p[1] - q[1])
            if d <= radius:
                out.append((d, wid, k, w.cum[k] + t * (w.cum[k + 1] - w.cum[k]), q))
        out.sort()
        return out

    def shared(self, a, b):
        key = (a, b)
        if key not in self._shared:
            wa, wb = self.ways[a], self.ways[b]
            self._shared[key] = [n for n in wa.pos if n in wb.pos]
        return self._shared[key]

    def between(self, wid, p0, p1):
        """Nodes of the way passed going from position p0 to p1 (arrival inclusive, departure exclusive)."""
        w = self.ways[wid]
        if p1 > p0:
            return [w.nodes[k] for k in range(len(w.nodes)) if p0 < w.cum[k] <= p1]
        return [w.nodes[k] for k in range(len(w.nodes) - 1, -1, -1) if p1 <= w.cum[k] < p0]

    def dijkstra(self, a, b, limit=250.0):
        """Node sequence from candidate a to candidate b through the network, or None."""
        wa, wb = self.ways[a[1]], self.ways[b[1]]
        src = {wa.nodes[a[2]]: a[3] - wa.cum[a[2]], wa.nodes[a[2] + 1]: wa.cum[a[2] + 1] - a[3]}
        dst = {wb.nodes[b[2]]: b[3] - wb.cum[b[2]], wb.nodes[b[2] + 1]: wb.cum[b[2] + 1] - b[3]}
        best, prev, heap = dict(src), {}, [(d, n) for n, d in src.items()]
        heapq.heapify(heap)
        done, goal, gcost = set(), None, limit
        while heap:
            d, n = heapq.heappop(heap)
            if n in done or d > gcost:
                continue
            done.add(n)
            if n in dst and d + dst[n] < gcost:
                goal, gcost = n, d + dst[n]
            for m, _ in self.adj.get(n, ()):
                nd = d + math.hypot(xy(*m)[0] - xy(*n)[0], xy(*m)[1] - xy(*n)[1])
                if nd < best.get(m, limit):
                    best[m], prev[m] = nd, n
                    heapq.heappush(heap, (nd, m))
        if goal is None:
            return None
        seq = [goal]
        while seq[-1] in prev:
            seq.append(prev[seq[-1]])
        return seq[::-1]

    def arms(self, node):
        """Ways leaving a node: [(first neighbour node, way, bearing over LEG metres)]."""
        out = []
        for nb, wid in self.adj.get(node, ()):
            prev, cur, d, w = node, nb, 0.0, wid
            a = xy(*node)
            while True:
                pa, pb = xy(*prev), xy(*cur)
                seg = math.hypot(pb[0] - pa[0], pb[1] - pa[1])
                if d + seg >= LEG:
                    t = (LEG - d) / seg
                    end = (pa[0] + t * (pb[0] - pa[0]), pa[1] + t * (pb[1] - pa[1]))
                    break
                d += seg
                end = pb
                nxt = [(m, ww) for m, ww in self.adj.get(cur, ()) if m != prev]
                same = [x for x in nxt if x[1] == w]
                if same:
                    prev, (cur, w) = cur, same[0]
                elif len(nxt) == 1:           # way was split here, nothing else joins: keep going
                    prev, (cur, w) = cur, nxt[0]
                else:
                    break
            out.append((nb, self.ways[wid], bearing(a, end)))
        return out


# ---------------------------------------------------------------- map matching

def match(net, P):
    """Viterbi over candidate way segments. -> per route point a candidate tuple or None."""
    cands = []
    for p in P:
        c = net.near(p, MATCH_RADIUS)
        ride = [x for x in c if net.ways[x[1]].cls < FOOT]
        if ride and ride[0][0] <= FOOT_ONLY_IF:
            c = ride
        cands.append(c[:16])

    def trans(a, b, d):
        if a[1] == b[1]:
            return abs(abs(b[3] - a[3]) - d) / BETA
        sh = net.shared(a[1], b[1])
        if sh:
            wa, wb = net.ways[a[1]], net.ways[b[1]]
            return min(abs(abs(a[3] - wa.pos[n]) + abs(b[3] - wb.pos[n]) - d) for n in sh) / BETA + SWITCH_PEN
        return JUMP_PEN + math.hypot(a[4][0] - b[4][0], a[4][1] - b[4][1]) / BETA

    res = [None] * len(P)
    i = 0
    while i < len(P):
        if not cands[i]:
            i += 1
            continue
        j = i
        while j + 1 < len(P) and cands[j + 1]:
            j += 1
        cost = [0.5 * (c[0] / SIGMA) ** 2 for c in cands[i]]
        back = []
        for k in range(i + 1, j + 1):
            d = math.hypot(P[k][0] - P[k - 1][0], P[k][1] - P[k - 1][1])
            nc, nb = [], []
            for c in cands[k]:
                best, bi = min((cost[m] + trans(a, c, d), m) for m, a in enumerate(cands[k - 1]))
                nc.append(best + 0.5 * (c[0] / SIGMA) ** 2)
                nb.append(bi)
            cost = nc
            back.append(nb)
        m = min(range(len(cost)), key=cost.__getitem__)
        for k in range(j, i - 1, -1):
            res[k] = cands[k][m]
            if k > i:
                m = back[k - i - 1][m]
        i = j + 1
    return res


def passed_nodes(net, M):
    """-> [(node, route index at which it has been reached)], GPS jitter removed."""
    ev = []
    for i in range(1, len(M)):
        a, b = M[i - 1], M[i]
        if a is None or b is None:
            continue
        if a[1] == b[1]:
            seq = net.between(a[1], a[3], b[3])
        else:
            sh = net.shared(a[1], b[1])
            wa, wb = net.ways[a[1]], net.ways[b[1]]
            seq = None
            if sh:
                n = min(sh, key=lambda n: abs(a[3] - wa.pos[n]) + abs(b[3] - wb.pos[n]))
                if abs(a[3] - wa.pos[n]) + abs(b[3] - wb.pos[n]) < 80.0:
                    seq = net.between(a[1], a[3], wa.pos[n])
                    if not seq or seq[-1] != n:
                        seq.append(n)
                    seq += net.between(b[1], wb.pos[n], b[3])
            if seq is None:
                seq = net.dijkstra(a, b) or []
        for n in seq:
            if not ev or ev[-1][0] != n:
                ev.append((n, i))
    return ev


# ---------------------------------------------------------------- cues

def kind_of(turn):
    a = abs(turn)
    if a < T_STRAIGHT:
        return "S"
    side = "R" if turn > 0 else "L"
    return ("S" if a < T_SLIGHT else "" if a <= T_TURN else "U") + side


def route_at(P, D, s):
    """xy on the route polyline at route distance s (D = own cumulative distances)."""
    s = max(0.0, min(D[-1], s))
    lo, hi = 0, len(D) - 1
    while hi - lo > 1:
        mid = (lo + hi) // 2
        if D[mid] <= s:
            lo = mid
        else:
            hi = mid
    t = 0.0 if D[hi] == D[lo] else (s - D[lo]) / (D[hi] - D[lo])
    return (P[lo][0] + t * (P[hi][0] - P[lo][0]), P[lo][1] + t * (P[hi][1] - P[lo][1]))


def project(P, D, q, i):
    """Route distance of the point on the route nearest to q, searched around index i."""
    best = (1e9, D[i])
    for k in range(max(0, i - 4), min(len(P) - 1, i + 3)):
        (ax, ay), (bx, by) = P[k], P[k + 1]
        dx, dy = bx - ax, by - ay
        L2 = dx * dx + dy * dy
        t = 0.0 if L2 == 0 else max(0.0, min(1.0, ((q[0] - ax) * dx + (q[1] - ay) * dy) / L2))
        d = math.hypot(q[0] - ax - t * dx, q[1] - ay - t * dy)
        if d < best[0]:
            best = (d, D[k] + t * (D[k + 1] - D[k]))
    return best[1]


def find_cues(net, pts):
    P = [xy(p[0], p[1]) for p in pts]
    D = [0.0]
    for a, b in zip(P, P[1:]):
        D.append(D[-1] + math.hypot(b[0] - a[0], b[1] - a[1]))
    M = match(net, P)
    # stretches ridden on something OSM does not have (or with bad GPS): no junctions are derived there
    off, k = [], 0
    while k < len(M):
        e = k
        while e < len(M) and M[e] and M[e][0] > OFF_NET:
            e += 1
        if e - k >= 3:
            off.append((k, e - 1, max(M[q][0] for q in range(k, e))))
            M[k:e] = [None] * (e - k)
        k = max(e, k + 1)
    ev = passed_nodes(net, M)
    # GPS jitter: x, y, x within JITTER metres of route is not an out-and-back
    changed = True
    while changed:
        changed = False
        for k in range(1, len(ev) - 1):
            if ev[k - 1][0] == ev[k + 1][0] and D[ev[k + 1][1]] - D[ev[k - 1][1]] < JITTER:
                del ev[k:k + 2]
                changed = True
                break

    junctions, last_seen, foot_only = [], {}, 0
    for k, (node, i) in enumerate(ev):
        arms = net.arms(node)
        if len(arms) < 3:
            continue
        s = project(P, D, xy(*node), i)
        if node in last_seen and s - last_seen[node] < 2 * JITTER:
            continue
        last_seen[node] = s
        here = route_at(P, D, s)
        b_in = bearing(route_at(P, D, s - LEG), here)
        b_out = bearing(here, route_at(P, D, s + LEG))
        prev = ev[k - 1][0] if k > 0 else None
        nxt = ev[k + 1][0] if k + 1 < len(ev) else None
        arm_in = next((a for a in arms if a[0] == prev), None) or \
            min(arms, key=lambda a: abs(angdiff(a[2], b_in + 180.0)))
        rest = [a for a in arms if a is not arm_in] or arms
        arm_out = next((a for a in rest if a[0] == nxt), None) or \
            min(rest, key=lambda a: abs(angdiff(a[2], b_out)))
        others = [a for a in arms if a is not arm_in and a is not arm_out]
        ahead = (arm_in[2] + 180.0) % 360.0          # straight ahead, from the OSM geometry
        w_in, w_out = arm_in[1], arm_out[1]
        ride = [a for a in others if a[1].cls < FOOT]
        if not ride:
            foot_only += 1    # only hiking-only ways join: not a decision point for a bike
            continue
        sig = [a for a in ride if a[1].cls != SERVICE]
        kind = kind_of(angdiff(b_out, b_in))
        same_name = w_in.name == w_out.name
        out_dev = abs(angdiff(arm_out[2], ahead))
        why = None
        note = ""
        if kind != "S":
            if not sig and same_name:
                note = "only driveways/service ways join"
            elif (kind in ("SL", "SR") and same_name and w_in.cls == w_out.cls
                  and all(abs(angdiff(a[2], ahead)) >= OBVIOUS for a in sig)):
                # a bend in the way being followed; everything else leaves well off to the side or behind
                note = "obvious continuation"
            else:
                why = "turn"
        else:
            fork = [a for a in sig if abs(angdiff(a[2], ahead)) <= max(FORK, out_dev + 10.0)]
            if fork:
                side = "left" if angdiff(arm_out[2], fork[0][2]) < 0 else "right"
                why = "fork, keep " + side
            elif (not same_name or w_in.cls != w_out.cls) and any(a[1].cls <= w_out.cls for a in sig):
                why = "way changes"
        idx = min(range(max(0, i - 4), min(len(P), i + 4)), key=lambda q: abs(D[q] - s))
        junctions.append({
            "idx": idx, "s": s, "kind": kind, "why": why, "name": w_out.name, "before": w_in.name,
            "hw": w_out.hw, "hw_before": w_in.hw, "node": node, "note": note,
            "out_dev": round(angdiff(arm_out[2], ahead)),
            "others": [(a[1].name, a[1].hw, a[1].cls, round(angdiff(a[2], ahead))) for a in others],
        })

    cues = []
    for j in junctions:
        if not j["why"]:
            continue
        if cues and j["s"] - cues[-1]["s"] < MERGE:
            keep = dict(j) if RANK[j["kind"]] > RANK[cues[-1]["kind"]] else dict(cues[-1])
            if j["name"]:                              # the last named way the rider ends up on
                keep["name"], keep["hw"] = j["name"], j["hw"]
            else:
                keep["name"], keep["hw"] = cues[-1]["name"], cues[-1]["hw"]
            keep["before"], keep["hw_before"] = cues[-1]["before"], cues[-1]["hw_before"]
            keep["merged"] = cues[-1].get("merged", [cues[-1]]) + [j]
            keep["s"] = cues[-1]["s"] if keep["idx"] == cues[-1]["idx"] else j["s"]
            cues[-1] = keep
        else:
            cues.append(dict(j))
    top = max(range(len(pts)), key=lambda q: pts[q][2])
    out = [[c["idx"], c["kind"], c["name"], pts[c["idx"]][3]] for c in cues]
    out.append([top, "TOP", net.ways[M[top][1]].name if M[top] else "", pts[top][3]])
    out.append([len(pts) - 1, "END", "", pts[-1][3]])
    out.sort(key=lambda c: (c[0], c[1] == "END"))
    unmatched = sum(m is None for m in M) - sum(b - a + 1 for a, b, _ in off)
    far = sum(1 for m in M if m and m[0] > OFF_NET)
    foot = sum(1 for m in M if m and net.ways[m[1]].cls == FOOT)
    return out, cues, junctions, {"unmatched": unmatched, "far": far, "foot": foot, "M": M, "off": off,
                                  "foot_only_junctions": foot_only}


# ---------------------------------------------------------------- a route

CORRIDOR = 500.0          # m, ways farther than this from the route are not looked at


def corridor_elements(points, tiles):
    """Highway ways from the given tiles that have a node within ~CORRIDOR of the track."""
    kx = 111320.0 * math.cos(math.radians(points[len(points) // 2][0]))
    g = CORRIDOR
    occupied = set()
    for p in points:
        cx, cy = int(p[1] * kx // g), int(p[0] * KY // g)
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                occupied.add((cx + dx, cy + dy))
    out, seen = [], set()
    for t in sorted(tiles):
        for el in osm.elements(t):
            if el["id"] in seen or "highway" not in el.get("tags", {}):
                continue
            if any(gm and (int(gm["lon"] * kx // g), int(gm["lat"] * KY // g)) in occupied for gm in el.get("geometry", ())):
                seen.add(el["id"])
                out.append(el)
    return out


def cues_for(points):
    """-> ([[point index, kind, name of the way after it, metres along the route], ...], notes for the person)."""
    global KX
    KX = 111320.0 * math.cos(math.radians((min(p[0] for p in points) + max(p[0] for p in points)) / 2))
    els = corridor_elements(points, osm.tiles_for(points))
    if not els:
        return [], ["no road or path on the map near this route: no cues"]
    cues, _, _, st = find_cues(Net(els), points)
    notes = ["%.1f to %.1f km is not on a road or path of the map: no cues there" % (points[a][3] / 1000, points[b][3] / 1000)
             for a, b, _ in st["off"]]
    if st["unmatched"]:
        notes.append("%d single points are more than %d m from any road or path" % (st["unmatched"], MATCH_RADIUS))
    return cues, notes
