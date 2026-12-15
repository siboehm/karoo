# mapdata: routes and turn cues

`build_route.py` turns a GPX file into the JSON the app follows. Python 3.9 or newer, nothing to install; macOS, Windows
(`py` instead of `python3`) and Linux.

    python3 tools/mapdata/build_route.py loop.gpx --cues        # writes loop.json beside it
    ./dev route loop.json                                       # puts it on the Karoo, over the cable

| Option | |
| --- | --- |
| `--name "Sunday loop"` | the name the app shows; otherwise the GPX's own, or the file's |
| `-o FILE` | where to write |
| `--cues` | adds turn cues |
| `--offline` | with `--cues`: use only map data that is already here, download nothing |

Take the GPX from wherever the route was made: Strava, Komoot, RideWithGPS and others export one. A recorded ride works
too. It should have elevations; without them the route is flat and the climb page stays empty.

## What turn cues need

Map data, from OpenStreetMap's free Overpass servers: no account, no key, and not the Karoo's own map files. The country
is cut into fixed tiles of about 5.5 x 9 km. The tiles a route touches are asked for once and kept in `cache/`, so a
second route in the same area needs no network. The request names the tile, not the route. The servers are often busy:
the script tries five times, with pauses, and then says so; run it again later, it goes on where it stopped. In a city a
tile can be 5 MB or more.

Without `--cues` nothing is downloaded, and the app follows the line but announces no turns.

## The route file

    {
      "name": "Sunday loop",
      "points": [[33.287100, -116.868600, 830.0, 0.0], [33.287220, -116.868590, 830.6, 13.4]],
      "cues": [[214, "L", "Canfield Road"]]
    }

- `points`: latitude, longitude, elevation in metres, distance from the start in metres. One every 10 to 20 m: the app
  finds the rider's place by the nearest point, so long gaps are filled.
- `cues`, optional: index into `points`, kind, name of the road after it. Kinds: `S` straight on at a fork, `SL` `SR`
  slight, `L` `R` turn, `UL` `UR` hairpin or U-turn, `TOP` the highest point, `END` the end.
- `time_s` and `km_s`, optional and not written by this script: the expected moving time in seconds, and the same at each
  full kilometre. With them the app shows how far ahead of or behind the plan you are.

## How cues are chosen

The aim: every turn one could miss, and no turn that is obvious, such as a bend in the only road. So a cue needs a real
choice and a plausible way to go wrong. All numbers are judgments; they stand at the top of `cues.py`.

The map data has geometry and tags but no node ids. Two ways that share a node have the identical coordinate pair, so
that pair is used as the node's identity.

1. Map matching: Viterbi over the way segments within 30 m of each route point. Cost = distance to the way
   (sigma 6 m) + mismatch between the distance travelled on the route and along the ways (4 m), with a small
   penalty for changing way at a shared node and a large one for jumping between unconnected ways. Foot-only
   ways (cls 6) are candidates only where no rideable way is within 15 m. Three or more consecutive points
   over 15 m from their way count as "off the OSM network"; no junctions are derived there.
2. The OSM nodes the route passes are read off the matched positions (shortest path through the network
   where consecutive points are on ways that do not touch). A node passed again within 50 m of route is GPS
   jitter. A junction is a passed node with three or more arms; it is a decision point if an arm other than
   the one the route arrives on and the one it leaves on is rideable (cls 0-5). Junctions where only
   foot-only ways join are counted and otherwise ignored.
3. Turn kind: bearing of the 30 m of route before the node against the 30 m after: under 25 deg `S`, 25-60
   slight, 60-135 `L`/`R`, over 135 `U`. The angles of the other arms are measured
   over 30 m of OSM geometry against the arm the route arrives on.
4. A cue is emitted when
   - the route turns, unless (a) only `service` ways join and the name does not change, or (b) "obvious
     continuation": the turn is only slight, the route stays on the same name and class, and every other
     non-service arm leaves at 60 deg or more from straight ahead (a bend in the road with a side road);
   - the route goes straight and another non-service arm leaves within 25 deg of straight ahead (or no more
     than 10 deg farther out than the route's own arm): a fork;
   - the route goes straight, the name or class changes, and another non-service arm of the same or a higher
     class leaves the junction.
5. Cues less than 40 m apart are merged: the sharper kind and its point are kept, with the last non-empty name.

Known limits: a stretch that is not on the map gives no cues, including where it rejoins a road. Kinds come from the line
of the route, so one junction can be `R` uphill and `SL` downhill. A fork cue is `S`; it does not say which side to keep.

## ways.bin

The fallback map. The app draws the Karoo's own offline maps when the device has them and this file only when it has
none (an emulator, the screenshots). One area, built into the app:

    python3 tools/mapdata/build_map.py 33.25 -117.0 33.4 -116.75      # south west north east, about 30 km at most

Little-endian.

- 5 bytes magic ASCII `SMAP1`
- int32 nNames; then for each name: uint16 byteLength + UTF-8 bytes
- int32 nWays; then for each way:
  - uint8 cls: 0 = motorway/trunk (+_link), 1 = primary/secondary (+_link), 2 = tertiary/unclassified/
    residential/living_street, 3 = service, 4 = track (fire roads), 5 = path/cycleway/bridleway where bicycle
    is not explicitly forbidden (singletrack / multi-use), 6 = footway/steps/pedestrian and any path with
    bicycle=no (hiking only), 7 = waterway line, 8 = coastline or water outline
  - uint8 flags: bit0 = bicycle explicitly allowed (bicycle=yes|designated|permissive), bit1 = bicycle=no,
    bit2 = unpaved (surface in dirt/gravel/ground/unpaved/earth/compacted/fine_gravel/sand/grass/mud/rock/
    pebblestone/woodchips, or highway=track/path without a surface tag)
  - int32 nameIndex (-1 if unnamed)
  - uint16 nPoints (ways longer than 512 points are split into consecutive chunks that share the joining point)
  - nPoints × (int32 lat×1e6, int32 lon×1e6)
- int32 nLabels; then for each label: uint8 kind (0 = peak, 1 = town/city/village, 2 = suburb/neighbourhood/
  locality/hamlet), int32 lat×1e6, int32 lon×1e6, int32 ele_m (or -1), uint16 byteLength + UTF-8 name

Ways are stored sorted by cls descending (water first, motorways last), so drawing in file order puts roads
on top.

What is left out: highway=proposed/construction/abandoned; highway values that are not routes (platform,
rest_area, ...); ways of cls 3–6 with access=private|no, unless bicycle or foot is explicitly allowed on
them. cls 0–1 ways without a name use their `ref` as the name. Geometry is simplified with Douglas-Peucker
(3 m for cls 0–3, 2 m for cls 4–8). Water comes from ways tagged natural=water plus the outer ways of
natural=water multipolygon relations.

## Tests

    cd tools/mapdata
    python3 -m unittest

They use a made-up village and no network.

## Licence

Map data (c) OpenStreetMap contributors, Open Database License (ODbL), https://www.openstreetmap.org/copyright. A map
made from it must show that attribution. `cache/` is not part of the repository.
