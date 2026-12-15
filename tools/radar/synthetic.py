"""Makes radar streams out of nothing, for the tests: `python3 tools/radar/synthetic.py` writes fixtures/synthetic.txt.

The fixture is 45 s of an invented road in the middle of the ocean: a bike at 4 m/s, a line of cars that passes it, one
car that turns off and one that stays behind. It is what the app would log, in the radar's own format, with up to five
vehicles in one scan (so that scans come in several notifications). No part of it was recorded.
"""
import os

T0 = 1_900_000_000_000                                  # an invented time
LAT, LON = 10.0, -30.0                                  # open Atlantic
RIDER_MS = 4.0
FIXTURE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixtures", "synthetic.txt")

CAR, TRUCK, BIKE = (26, (4.0, 1.75)), (36, (15.0, 2.25)), (16, (2.0, 1.0))


def seq_byte(n):
    """The scan number as the radar writes it: its low four bits in the high nibble, the other two in bits 2 and 3."""
    return ((n & 0x0f) << 4) | ((n >> 4) << 2)


def target(tid, y, vy, x=-2.5, cls=26, size=(4.0, 1.75)):
    """One 9-byte record: vehicle `tid`, y metres behind, x metres to the side, its y changing by vy m/s."""
    packed = (int(round(x * 10)) & 0x7ff) | ((int(round(y * 10)) & 0x1fff) << 11)
    return bytes([tid, cls, packed & 0xff, (packed >> 8) & 0xff, packed >> 16, int(size[0] * 4), int(size[1] * 4), int(vy * 2) & 0xff, 0x80])


def notifications(n, targets):
    """One scan as the radar sends it: two targets to a notification, all but the last marked "more follows"."""
    parts = [targets[i:i + 2] for i in range(0, len(targets), 2)] or [[]]
    return [bytes([0x02 if i == len(parts) - 1 else 0x00, seq_byte(n % 64)]) + b"".join(p) for i, p in enumerate(parts)]


# id, kind, seconds it is seen from and until, y at first sight, speed of y, x
ROAD = [
    (10, CAR, 3.0, 99.0, 90.0, -8.0, -2.4), (11, CAR, 4.0, 99.0, 115.0, -8.5, -2.6), (12, TRUCK, 5.5, 99.0, 140.0, -8.0, -2.9),
    (13, CAR, 7.0, 99.0, 150.0, -9.0, -2.2), (14, BIKE, 8.0, 99.0, 120.0, -6.5, -1.9),
    (20, CAR, 16.0, 22.0, 100.0, -7.0, -2.5),           # turns off 58 m behind
    (21, CAR, 24.0, 99.0, 110.0, -10.0, -3.0),
    (22, CAR, 30.0, 43.0, 45.0, 0.0, -1.0),             # stays 45 m behind
]


def fixture():
    """The lines of the fixture."""
    out = ["%d ble RADAR state=2 status=0" % T0]
    seen, scan = set(), 0
    for ms in range(0, 45_000, 125):                    # 8 scans a second
        t, s = T0 + ms, ms / 1000.0
        now = []
        for tid, (cls, size), born, dies, y0, vy, x in ROAD:
            y = y0 + vy * (s - born)
            if born <= s < dies and y > -4.0:
                now.append(target(tid, y, vy, x, cls, size))
                if tid not in seen and not seen & set(range(tid - tid % 10, tid + 10)):
                    out.append("%d sound radar sent=true" % t)
                seen.add(tid)
        if now:                                         # the app does not log scans with nothing in them
            out += ["%d radar 3204 %s" % (t + 2 * i, part.hex()) for i, part in enumerate(notifications(scan, now))]
        if ms % 1000 == 500:
            out.append("%d gps %.6f %.6f alt=20.0 acc=3.0 spd=%.2f brg=0 sacc=0.50 bacc=5" % (t + 20, LAT + RIDER_MS * s / 110540.0, LON, RIDER_MS))
            out.append("%d radar 3204 06%02x050000%02x" % (t + 30, seq_byte(scan % 64), int(RIDER_MS * 4)))
        scan += 1
    return out


if __name__ == "__main__":
    with open(FIXTURE, "w", newline="\n") as f:
        f.write("\n".join(fixture()) + "\n")
    print(FIXTURE)
