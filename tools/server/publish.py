"""From the server to the bucket: routes, workouts, the FTP, which logs have arrived, and a new build of the app.

`out/manifest` lists the other objects with their sha256 and a sequence number that only grows; the Karoo takes nothing
older than what it has. An object that changes gets a new name, the manifest is replaced last, and then everything under
`out/` that the manifest does not name is deleted.
"""
import datetime
import hashlib
import json
import os
import re
import time

import b2
import wire

LOG_RE = re.compile(r"^ride-\d{8}-\d{6}\.log\Z")
MAX_ACK_LOGS = 400                           # the newest; older ones were confirmed long ago
MAX_ROUTES, MAX_POINTS = 500, 60_000
MAX_WORKOUTS, DAYS_BACK, DAYS_AHEAD = 40, 1, 14
MAX_LIST = 5000
MAX_OBJECTS = 1000                           # the app refuses a longer manifest
CLIMB_STEP_M = 3.0


def compact(data):
    return json.dumps(data, separators=(",", ":"), sort_keys=True).encode("ascii")


def slug(name):
    """A file name as the app allows it in an object's role: lower case, digits, `_` and `-`."""
    return re.sub(r"[^a-z0-9_-]+", "-", name.lower()).strip("-")[:48]


def json_files(folder):
    """(id, path) of the .json files of a folder, by name. Two names that give the same id: the first has it."""
    out = {}
    if folder and os.path.isdir(folder):
        for name in sorted(os.listdir(folder)):
            if name.endswith(".json") and slug(name[:-5]):
                out.setdefault(slug(name[:-5]), os.path.join(folder, name))
    return out.items()


def climb(points):
    """Metres up, in steps of CLIMB_STEP_M so that noise does not add up."""
    up, low = 0.0, points[0][2]
    for p in points:
        if p[2] < low:
            low = p[2]
        elif p[2] - low >= CLIMB_STEP_M:
            up, low = up + p[2] - low, p[2]
    return up


def routes(folder, skipped):
    """`routes.json`, the list the Karoo shows, and one `route/<id>.json` for each file that tools/mapdata/build_route.py
    has made. A file may also have "starred": true, which lists it first. A file that cannot be used is left out."""
    out, listing = {}, []
    for rid, path in json_files(folder):
        try:
            if len(listing) >= MAX_ROUTES:
                raise ValueError("too many routes")
            with open(path, encoding="utf-8") as f:
                r = json.load(f)
            points = [[round(float(p[0]), 6), round(float(p[1]), 6), round(float(p[2]), 1), round(float(p[3]), 1)] for p in r["points"]]
            if not 2 <= len(points) <= MAX_POINTS or not all(abs(p[0]) <= 90 and abs(p[1]) <= 180 for p in points):
                raise ValueError("points")
            cues = [[int(c[0]), str(c[1]), str(c[2])[:60]] for c in r["cues"]] if r.get("cues") else None
            name, seconds, km = str(r.get("name") or rid)[:80], r.get("time_s"), r.get("km_s")
            added = datetime.datetime.fromtimestamp(os.path.getmtime(path), datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
            out["route/%s.json" % rid] = compact({"id": rid, "name": name, "points": points, "cues": cues, "time_s": seconds, "km_s": km})
            listing.append({"id": rid, "name": name, "starred": bool(r.get("starred")), "added": added, "type": "ride",
                            "distance_m": round(points[-1][3]), "climb_m": round(climb(points)), "start": points[0][:2],
                            "points": len(points), "cues": len(cues) if cues else None,
                            "time_s": seconds, "time_low_s": None, "time_high_s": None, "rough": False})
        except (OSError, ValueError, KeyError, TypeError, IndexError, AttributeError):
            skipped.append(path)
    out["routes.json"] = compact({"routes": listing})
    return out


def workouts(folder, today, skipped):
    """({role: bytes}, the manifest's list) for the workout files (docs/workouts-format.md) planned from yesterday to two
    weeks ahead. Without a `planned_date` the app could not list one, so it is left out."""
    out, listing = {}, []
    first, last = (str(today + datetime.timedelta(days=d)) for d in (-DAYS_BACK, DAYS_AHEAD))
    for wid, path in json_files(folder):
        try:
            with open(path, encoding="utf-8") as f:
                w = json.load(f)
            day = datetime.datetime.strptime(w["planned_date"], "%Y-%m-%d").date().isoformat()
            steps = w.get("steps") or w.get("steps_outside") or w.get("steps_inside")
            entry = {"id": str(w["id"]), "file": "workout/%s.json" % wid, "planned_date": day, "name": str(w.get("name") or wid),
                     "kind": "", "duration_s": int(w.get("duration_s") or sum(s["s"] for s in steps)), "tss": int(w.get("tss") or 0), "if": 0}
            if w.get("schema") != 1:
                raise ValueError("schema")
        except (OSError, ValueError, KeyError, TypeError, AttributeError):
            skipped.append(path)
            continue
        if first <= day <= last:
            listing.append(entry)
            out[entry["file"]] = compact(w)
    listing = sorted(listing, key=lambda e: (e["planned_date"], e["id"]))[:MAX_WORKOUTS]
    return {e["file"]: out[e["file"]] for e in listing}, listing


def acknowledgement(logs):
    """`ack.json`: how many bytes of each of the newest logs are here. An upload that B2 has confirmed can still get lost
    in the bucket; a log that stays short in this list is sent again by the Karoo."""
    sizes = {e.name: e.stat(follow_symlinks=False).st_size for e in os.scandir(logs)
             if LOG_RE.match(e.name) and e.is_file(follow_symlinks=False)} if os.path.isdir(logs) else {}
    return compact({"logs": {n: sizes[n] for n in sorted(sizes)[-MAX_ACK_LOGS:]}})


def publish(bucket, plain, listed_workouts, state_path, device_public, server_private, now_ms=None):
    """Brings `out/` in line with `plain` ({role: bytes}). Uploads only what changed. Returns the new state, which is also
    written to `state_path`."""
    now_ms = int(time.time() * 1000) if now_ms is None else now_ms
    if len(plain) > MAX_OBJECTS:
        raise ValueError("too many objects")
    try:
        with open(state_path, encoding="utf-8") as f:
            state = json.load(f)
    except (OSError, ValueError):
        state = {}
    with open(device_public, "rb") as f:
        device_key = hashlib.sha256(f.read()).hexdigest()
    before = state.get("objects", {}) if state.get("device_key") == device_key else {}      # a new key: seal everything again
    stored = bucket.list("out/", MAX_LIST)
    # By id and not by name: whoever holds the Karoo's key can store another version under one of our names.
    ids = {o["id"] for o in stored if not o["hide"]}
    objects, uploaded = {}, 0
    for role in sorted(plain):
        digest = hashlib.sha256(plain[role]).hexdigest()
        old = before.get(role)
        if old and old["plain_sha256"] == digest and old["id"] in ids:
            objects[role] = old
            continue
        blob = wire.seal_out(role, plain[role], device_public, server_private)
        sha = hashlib.sha256(blob).hexdigest()
        name = "out/c/" + sha[:40]
        objects[role] = {"plain_sha256": digest, "object": name, "sha256": sha, "size": len(blob), "id": bucket.upload(name, blob)}
        uploaded += 1
    manifest_id, seq = state.get("manifest_id"), state.get("seq", 0)
    if uploaded or set(objects) != set(before) or listed_workouts != state.get("workouts") or manifest_id not in ids:
        seq = max(seq + 1, now_ms)            # at least the clock, so that it grows even when the state file was lost
        manifest = compact({"format": wire.VERSION, "seq": seq, "time_ms": now_ms, "workouts": listed_workouts, "objects": [
            {"name": role, "object": o["object"], "sha256": o["sha256"], "size": o["size"]} for role, o in sorted(objects.items())]})
        manifest_id = bucket.upload("out/manifest", wire.seal_out("manifest", manifest, device_public, server_private))
        uploaded += 1
    # Written down before anything is cleared away: a delete that fails must not make the next pass publish it all again.
    state = {"seq": seq, "device_key": device_key, "objects": objects, "manifest_id": manifest_id, "workouts": listed_workouts}
    write_json(state_path, state)
    # What we did not store for this manifest goes: replaced objects, older manifests, hide markers, a stranger's objects.
    keep = {o["id"] for o in objects.values()} | {manifest_id}
    deleted = 0
    for o in stored:
        if o["id"] not in keep:
            try:
                bucket.delete(o["name"], o["id"])
                deleted += 1
            except b2.B2Error:
                pass                          # still listed next time
    return dict(state, uploaded=uploaded, deleted=deleted)


def write_json(path, data):
    with open(path + ".part", "w", encoding="utf-8") as f:
        json.dump(data, f, indent=1)
        f.write("\n")
    os.replace(path + ".part", path)
