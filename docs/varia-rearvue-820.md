# Garmin Varia RearVue 820: Bluetooth and ANT+ protocol

Radar tail light, firmware 6.70. Marks: **[M]** measured here (one unit, about 209,000 radar scans and 342,000 target records from ride logs), **[P]** public, **[I]** inferred. Device number 12345 (`39 30`) in the examples is made up; serials are zeroed.

Code: `Radar.kt` (V2 decoder), `Light.kt` (lamp), `LightNet.kt` (ANT+ wake and standby), `tools/radar/radar.py` (offline decoder).

## Prior work

[partymola/bike-radar-docs](https://github.com/partymola/bike-radar-docs) (`PROTOCOL.md`) documented the GATT table, the V1 and V2 streams, the 9-byte target record and the lamp commands for this model first. Read it. It builds on [rale/radarble](https://github.com/rale/radarble) and others for V1. New here:

- how one scan is split over several V2 notifications, and how to put it together;
- V2 starts without the write handshake on `6a4e2821`;
- the own-speed byte goes past 63;
- waking the unit and sending it to standby over ANT+ Bike Lights;
- battery drain, awake and in standby.

## Bluetooth services

Base UUID `6a4eXXXX-667b-11e3-949a-0800200c9a66`. Advertises `0xFE1F` and `6a4e3200`, name `RearVue8...` [P].

| Service | Characteristic | Properties | Use |
| --- | --- | --- | --- |
| `6a4e2800` | `6a4e2811` | notify | Garmin multi-link channel, replies [P] |
| | `6a4e2821` | write | Garmin multi-link channel, requests [P] |
| `6a4e2f00` | `6a4e2f11` | indicate, write | lamp commands and their acknowledgements [P][M] |
| | `6a4e2f12` | notify | not used here |
| | `6a4e2f14` | notify | lamp state and configuration [P][M] |
| `6a4e3200` | `6a4e3203` | notify | radar V1 [P] |
| | `6a4e3204` | notify | radar V2 [P][M] |
| `180f` | `2a19` | read, notify | battery, percent [P][M] |

## Getting the V2 stream

What this app does, with no write to `6a4e2821` and no MTU request [M]:

1. Connect, discover services.
2. Read `2a19`.
3. Enable, one at a time, each after the previous descriptor write has returned: `6a4e2f11` (indicate), `6a4e2811`, `2a19`, `6a4e3204`, `6a4e2f14` (notify).
4. Never subscribe to `6a4e3203`.

V2 data came in 148 of 157 logged connections, 1.5 s (median) after the connect; the other 9 were short, or had no targets to log [M].

- partymola's notes list six writes to `6a4e2821` as necessary but not sufficient [P]. They were not needed here. Not excluded: this unit was bonded once with Android's `createBond()` (Android 12, about 1.3 s, no dialog), and it may remember something from that [I].
- Subscribing to `6a4e3203` first pins the unit to V1 until it is power-cycled [P]. Not tested here.
- `createBond()` from an app is reported to fail on a Pixel 10 with Android 16 [P].

## V1, `6a4e3203`

Not used here; all [P]. One byte `(sequence << 4) | 2` is a heartbeat, about 7 Hz. A threat packet is `1 + 3N` bytes: header, then per vehicle an id (bit 7: present), the distance in metres, and a flag of 0 or 1. On this model the third byte is not a speed, so compute speed from the distance.

## V2, `6a4e3204`

Byte 0 is the frame kind:

| Byte 0 | Length | Content | Frames logged [M] |
| --- | --- | --- | --- |
| `00` | 20 | targets, **more of this scan follows** | 38,939 |
| `02` | 2, 11, 20 | targets, **last or only part of the scan**; 2 bytes: nothing in view | 208,699 (without the 2-byte ones) |
| `06` | 5, 6 | device status, with own speed | 43,402 |
| `03` | 3 | status, not decoded | 81 |

### Putting a scan together [M]

With the default MTU a notification carries 20 bytes, which is two targets. A third vehicle comes in another notification.

- Byte 1 holds a 6-bit scan number: `(b >> 4) | ((b & 0x0c) << 2)`. All parts of a scan carry the same one. It counts 0 to 63 and wraps, without a gap in 13,003 of 13,015 steps on one ride.
- Collect `00` frames and close the scan with the `02` frame of the same number.
- Of 208,699 scans 84 % had one part, 14 % two, 2 % three, 0.3 % four.
- If you treat each notification as a full picture, vehicles flicker and the count is wrong in exactly the dense traffic where it matters.

About 8 scans a second.

### Target record, 9 bytes

Layout [P], confirmed against the logs [M]:

| Byte | Field |
| --- | --- |
| 0 | id |
| 1 | class |
| 2 to 4 | 24-bit little-endian: bits 0 to 10 lateral position x, signed, 0.1 m; bits 11 to 23 distance behind y, signed, 0.1 m |
| 5 | length, 0.25 m |
| 6 | width, 0.25 m |
| 7 | relative speed in y, signed, 0.5 m/s; negative is closing in |
| 8 | speed in x; always `0x80` (not available) in all 341,920 records |

Example: `02 4c | 38 1a c2 3f 16 10 07 f0 80`

    scan number   (0x4c >> 4) | ((0x4c & 0x0c) << 2) = 4 | 48 = 52
    id 0x38 = 56, class 0x1a = 26
    0x163fc2:     x = 0x7c2 -> -62 -> -6.2 m;  y = 0x2c7 = 711 -> 71.1 m
    0x10, 0x07    4.0 m x 1.75 m
    0xf0          -16 -> -8.0 m/s

Sizes are templates, not measurements [M]:

| Class | Length x width, records |
| --- | --- |
| 16 | 2.0 x 1.0 m (73,517), 4.0 x 1.75 m (45,349), 15.0 x 2.25 m (794) |
| 23 | 4.0 x 1.75 m (14,703), 2.0 x 1.0 m (7,444) |
| 26 | 4.0 x 1.75 m (151,945), 0 x 0 (31,394), 2.0 x 1.0 m (3,413) |
| 36 | 15.0 x 2.25 m (5,047), 4.0 x 1.75 m (965) |

What the classes mean exactly is not known. The size is the better guide: 15 m a truck or bus, 4 m a car, 2 m a motorcycle or bicycle [I].

### Own speed, `06` frame

`06 <scan> 05 00 00 <v>`: v is the unit's own speed in 0.25 m/s, about once a second while moving [M]. Against GPS: +0.35 m/s in the mean, standard deviation 0.67 m/s. Lowest value 2. Highest seen 92 (23 m/s), so it is **not** capped at 63, a question partymola's notes leave open.

### Behaviour of the target list [M]

- An id stays with a vehicle (median track 8 s, longest 146 s) and is used again later.
- The relative speed agrees with the change of y over time (median ratio 1.0).
- y runs from -15.5 m (already past) to 223.7 m.
- **An empty list does not mean a clear road.** Only vehicles that close in are listed. A car that settles at your speed behind you disappears from it. On the rides checked, 78 of 151 changes from "something" to "nothing" came without the last car ever having been seen to pass. Do not draw or sound that as "all clear".
- To count an overtake: the track's y comes down to about 0 with x within 6 m. If it vanishes further back, it did not pass.

## Lamp

Write to `6a4e2f11`, with response, after its indications are enabled: `06 09 01 TT` [P][M].

| TT | Mode [P] | Light and runtime (Garmin's manual) |
| --- | --- | --- |
| `11` | solid | 25 lm, 10 h |
| `12` | peloton | 8 lm, 15 h |
| `13` | day flash | 100 lm, 24 h |
| `14` | night flash | 40 lm, 11 h |
| `1f` | off (radar stays on) | 30 h |

- Acknowledgement: a 20-byte indication `20 06 01 09 01 00 ...`, for 79 of 79 writes [M]. It does not repeat the mode.
- `6a4e2f14` sends `01 <slot> ff <type>` when the mode is changed at the button, for example `01 00 ff 11` [P][M]. A mode set by the write above does not show up there [P].
- The longer blob on `6a4e2f14`, for example `00 60 00 00 00 00 12 00 00 00`, is not constant: byte 1 and byte 6 vary between connections [M]. Not decoded.

## ANT+: wake, standby, state

The unit sends on two ANT+ channels under one device number: Bike Lights (device type 35) and Bike Radar (device type 40). Both were received with period 4084 on RF 57, transmission type 5, at 7.5 to 8 messages a second [M]. The profiles are at [thisisant.com](https://www.thisisant.com/developer/ant-plus/device-profiles); a public user of the light profile is [SmartBikeLights](https://github.com/maca88/SmartBikeLights).

In **standby** the unit sends only the light channel: no Bluetooth advertising, no radar channel [M]. So Bluetooth cannot wake it. ANT+ can.

### Connect: page 33 (0x21)

Send as acknowledged data on a light channel (type 35) opened to the unit's device number [M]:

    21 01 01 AA 40 39 30 06
     |  |  |  |  |  |  |  +- low nibble of the transmission type of the shared channel
     |  |  |  |  |  +--+---- device number, little-endian (12345 here)
     |  |  |  |  +---------- light settings: leave the mode as it is
     |  |  |  +------------- controller id, your choice
     |  |  +---------------- one light
     |  +------------------- light index to give it: 1
     +---------------------- page 33

Field meanings in the last five bytes are our reading of the profile [I]; the bytes as a whole work [M].

State is in page 1, sent by the unit: the low 6 bits of byte 1 are the light index.

    01 00 6a 08 75 ff 00 00    index 0: not connected
    01 01 6a 08 aa ff 00 00    index 1: connected

The index goes to 1 within about 0.1 to 1 s. The unit leaves standby, its lamp comes on steady until a mode is set, and Bluetooth can be connected 3 to 4 s later. Bluetooth works beside the ANT+ connection [M].

### Keep-alive and the two-minute timeout [M]

Without any page from the controller the unit drops the connection after exactly two minutes and returns to standby. Any request keeps it. Every 20 s this app sends page 70, asking for page 18:

    46 00 ff ff ff 04 12 01

### Disconnect: page 32 (0x20) [M]

    20 01 AA 01 00 00 00 00

Index back to 0 within 0.3 s, the LED turns from green to blue, the unit is in standby a few seconds later. This is the same thing that happens when a Garmin computer is switched off; the manual describes that standby [P].

### When the connect is refused [M]

At first every connect was refused, over 50 of them, with different controller ids and transmission types. The answer was nothing, or page 7:

    07 AA 00 ff ff ff ff ff

After the unit was switched off and then on into pairing mode (hold the button until it is on, keep holding until the LED is purple), the next connect was taken within seconds, and all later ones too, on many days. Whether the restart or the pairing mode did it was not separated. Probably the unit was still tied to another controller [I].

### What does not put it to standby [M]

- The radar profile's shutdown command (device type 40, page 2, several variants): always answered `01 fe ff ff ff ff ff ff`, aborted.
- Lamp mode `1f`: only the lamp goes dark.
- Dropping the Bluetooth link: still awake seven minutes later, and for a day after that.

### Common pages [M]

| Page | Example | Meaning |
| --- | --- | --- |
| 0x50 | `50 ff ff 42 01 00 4c 12` | hardware 0x42, manufacturer 1 (Garmin), model 0x124c = 4684 |
| 0x51 | `51 ff 00 43 00 00 00 00` | software 0x43 = 67, supplemental 0: version (67 x 100 + 0) / 1000 = 6.700; last four bytes the serial |
| 0x52 | `52 ff 01 00 00 00 c4 33` | battery: status 3 (ok), 3 + 0xc4/256 = 3.77 V |

Page 0x52, byte 7: bits 4 to 6 status, low nibble whole volts. Status 6 (reserved in the profile) was seen while the unit was full and on the charger.

## Battery [M]

| State | Drain |
| --- | --- |
| Awake, no computer connected, not moving | 2.4 to 2.6 % an hour (92 to 31 % in 25.6 h, 95 to 25 % in 27.4 h) |
| Riding, radar and day flash, Bluetooth | 5 to 7 % an hour |
| Standby | no change in 31 and 44 minutes; longer not measured |

Left on after a ride it is empty in under two days. It does not go to standby by itself when a Bluetooth app merely disconnects. That is the reason for the ANT+ part above.

## Firmware

The update file circulating in forums is a Garmin GCD container (`GARMIN` magic, type-length-value records; [gcd-parser](https://github.com/SWW13/gcd-parser) reads it). Its five payload regions (types 0x07d1 to 0x07d5) have 7.95 to 8.00 bits of entropy per byte, a flat histogram and no runs of zeros [M]. They are encrypted, or compressed without any header; there was nothing to disassemble.

- Over USB the unit is `091e:0003`, vendor specific, not mass storage [M].
- [garmin-flash-tool](https://github.com/naturalgeek/garmin-flash-tool) erases before it writes. Do not try it on a light you need.
- No Nordic DFU service is visible over Bluetooth [M]. `6a4e2800` is also the service of Garmin's watches, which [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge) implements [P].

## Not known

- Whether a factory-new, never bonded unit gives V2 without the `6a4e2821` writes.
- The `03` frames, the `6a4e2f14` blob, the meaning of the classes.
- Drain over days in standby.
- Anything about the 820's camera siblings.
