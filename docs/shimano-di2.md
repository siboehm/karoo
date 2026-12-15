# Shimano Di2 over Bluetooth LE: current gear, hood buttons, battery

Rear derailleur RD-R8150 (Ultegra 12-speed, 2x12), firmware 4.1.0.0. Reading only. Marks: **[M]** measured here (one bike, 1,894 gear changes on rides), **[P]** public, **[I]** inferred.

Code: `Di2Ble.kt`, `Gears.kt`.

## Short version

**The current gear can be read over Bluetooth**, from characteristic `00002ac1-5348-494d-414e-4f5f424c4500` of service `000018ef-5348-494d-414e-4f5f424c4500`. The derailleur has to be bonded, which needs no code and no Shimano app [M]. I know of no public description of this characteristic. Public projects ([Galo](https://github.com/diegogalindez/Galo), [Torqa, pull request 129](https://github.com/bossm8/Torqa/pull/129)) say that Bluetooth gives battery and buttons but not the gear.

Shimano's ANT network is the other way in. It is a dead end on a Karoo 3, see the end.

## Services

Base UUID `0000XXXX-5348-494d-414e-4f5f424c4500` (the tail is ASCII `SHIMANO_BLE` and a zero).

| Service | Characteristic | Properties | Content |
| --- | --- | --- | --- |
| `18ef` | `2ac0` | read, indicate | readable without a bond; not decoded |
| | **`2ac1`** | notify | **current gear** |
| | **`2ac2`** | indicate | **hood buttons, shift notices** |
| | `2ac3` | read, indicate | readable without a bond; not decoded |
| | `2ac4` | write, indicate | not touched |
| `18ff` | `2af4`, `2af6` to `2af8` and others | | the E-TUBE app's service, leave it alone: a read is refused (status 137) and starts pairing |
| `180f` | `2a19` | read | battery, percent; readable without a bond |

## Connecting [M]

1. The derailleur advertises after a press of a shift lever, as `RDR8150` plus a suffix, company id `0x044A`. Scan, press a lever.
2. Connect and call Android's `createBond()` once, with the bike standing. Done after about 6 s, "Just Works", no prompt seen.
3. Subscribe to `2ac2`, `2ac1`, `2ac0`, `2ac3`, one after the other. The first gear record comes within a second.
4. Later connections need no new bond.

The link can be held for a whole ride, and the bike shifts as always [M]. Shimano's manual says that gears do not shift while connected over Bluetooth LE; that seems to be about the E-TUBE app [I]. Try your bike on a stand first.

## `2ac1`: gear record [M]

17 bytes, first byte `00`, about four times a second, whether or not anything changed:

    00 06 03 02 02 06 0c 00 00 00 fb ee 12 ff ff ff ff

| Byte | Example | Meaning |
| --- | --- | --- |
| 0 | `00` | record type: gear |
| 1, 2 | `06 03` | constant here, not decoded |
| 3 | `02` | front position, 1 = small ring |
| 4 | `02` | number of front rings |
| 5 | `06` | rear position, **1 = biggest cog** |
| 6 | `0c` | number of rear cogs |
| 7 to 16 | | constant here, not decoded |

One upshift at the rear, then a front shift in synchronized mode, as logged:

    0006030102060c000000fbee12ffffffff    front 1/2, rear 6/12
    0006030102070c000000fbee12ffffffff    front 1/2, rear 7/12
    0006030202060c000000fbee12ffffffff    front 2/2, rear 6/12

How the decoding was checked: road speed (GPS) divided by cadence (from the pedals), in metres per crank turn, in steady pedalling over two rides, for each gear reported. If the bytes are right, the steps follow the cassette:

| Rear position | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 | 9 | 10 | 11 | 12 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Front 1, m/turn | 2.2 | 2.5 | 2.8 | 3.2 | 3.6 | 3.9 | 4.4 | | | | | |
| Front 2, m/turn | | 3.6 | 4.1 | 4.6 | 5.2 | 5.8 | 6.4 | 7.3 | 7.8 | 8.4 | 9.2 | 10.0 |

Most common values, to about 0.1. They rise at every step, differ between the two rings by the same factor (about 1.45), and fit an 11-34 cassette with 52/36 rings.

Other record types on the same characteristic: `01` (15 bytes, every 30 s), `04` (`04ffff`), `06` (`06111200000f`); not decoded. Accept only 17-byte records that begin with `00`, and check that the positions are between 1 and the counts.

## `2ac2`: buttons and notices [M]

Byte 0: high nibble the form, low nibble a counter that goes up by one per event. A counter that moves by more than one means missed events.

**Form 1, `1c NN`, two bytes: shift notice**

| NN | Meaning | Evidence |
| --- | --- | --- |
| `03` | arrived at the last gear | 38 of 40 at front 1 / rear 1 or front 2 / rear 12 |
| `04` | the next rear shift will bring a front shift with it (synchronized mode) | 115 of 115 in the gear where that is so, each within 1 s of a gear change |

These are the same numbers as the buzzer types 3 (over limit) and 4 (upcoming synchronized shift) that [ki2](https://github.com/valterc/ki2) lists for ANT [P]. Whether `03` also comes for a press when already at the end is not proven.

**Form 2, `2c C1 C2 C3 C4`, five bytes: hood buttons** (D-Fly channels 1 to 4)

    23 11 11 f0 f0      counter 3; channel 1: short, sequence 1; channel 2: short, sequence 1; channels 3 and 4 not assigned
    24 11 12 f0 f0      counter 4; only channel 2 changed: short press, sequence 2

Per channel: high nibble `1` short press, `2` long, `4` double, `f` not assigned; low nibble a sequence number. An event is a channel whose byte **changed** since the last frame. Take the first frame after connecting as the starting state, or an old press is played again. Short and double presses were seen here; the layout, with the long press, is also in [shimano-di2-media-controls](https://github.com/kelvkk/shimano-di2-media-controls) [P]. The buttons must have been given a D-Fly channel in the E-TUBE app.

## ANT: a dead end on the Karoo 3

Di2 also sends on a private ANT network, not ANT+: device type 1, period 8198, RF 57. The page layouts are in [ki2](https://github.com/valterc/ki2) [P]. The network key is not printed here; it is in Table 7 of the paper [MakeShift (WOOT 2024)](https://www.usenix.org/conference/woot24/presentation/motallebighomi) [P].

The Karoo 3's ANT service refused this channel every time it was asked, with `INVALID_REQUEST`: it does not allow RF 57 on a private network. Frequencies 50, 64 and 66 were accepted [M]. No Di2 page was ever received here, and the app no longer tries. An ordinary ANT stick should have no such limit [I].
