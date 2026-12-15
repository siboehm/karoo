# SRAM AXS: gears and battery over ANT+

A 12-speed AXS rear derailleur with a single chainring. Reading only. Marks: **[M]** measured here (one bike, ride logs), **[P]** public, **[I]** inferred. Device number 12345 is made up.

Code: `Gears.kt`.

## Short version

Use the ANT+ Shifting profile. It is open, needs no pairing and no key, and gives the gear four times a second. Bluetooth says only *that* something was shifted; the gear itself is encrypted.

## ANT+ Shifting

Device type 34, period 8192, RF 57, transmission type 5 [M]. The profile is at [thisisant.com](https://www.thisisant.com/developer/ant-plus/device-profiles).

### Page 1

    01 31 f1 06 2c 31 00 00

| Byte | Example | Meaning |
| --- | --- | --- |
| 0 | `01` | page |
| 1 | `31` | event count |
| 3 | `06` | bits 0 to 4 rear index, **0 = biggest cog** (31: not known); bits 5 to 7 front index (7: not known) |
| 4 | `2c` | number of gears, packed the same way: 12 rear, 1 front |
| 5 | `31` | shifts that could not be made: low nibble tried past the biggest cog, high nibble past the smallest |

Byte 5 was checked on the logs: all 4 steps of the low nibble came at index 0, all 13 of the high nibble at index 11 [M]. With it an app can say "no easier gear" when the rider presses at the end of the cassette, which the index alone cannot show.

Also received: pages 2, 5, 0x4e, 0x4f, 0x52 [M].

### Page 0x52, battery

    52 ff 22 4f 09 00 ef 17     rear derailleur, 7 + 0xef/256 = 7.93 V, status 1 (new)

Byte 2, high nibble: the component (2 is the rear derailleur here; see this [Garmin developer thread](https://forums.garmin.com/developer/connect-iq/f/discussion/430536/question-how-to-distinguish-components-for-electric-sram-shift-systems-via-antplus) for telling components apart). Byte 7: bits 4 to 6 status (1 new, 2 good, 3 ok, 4 low, 5 critical), low nibble whole volts; byte 6 the fraction. No percentage.

### Practical [M]

- Open a channel with **your** derailleur's number. The derailleurs of other riders are received too.
- Open a dedicated channel. A background scan shows a shift 0.6 s late in the median and up to 9 s late.
- The derailleur sleeps when the bike stands. Silence is normal then.

## Bluetooth

Advertises with company id `0x0933` and service data `0xFE51`. A public description of the advertisement is in [esphome-sram-axs](https://github.com/tarekrached/esphome-sram-axs/blob/main/docs/protocol.md) [P].

- `2a19`, battery in percent, can be read without a bond [M]. This is the only thing it is useful for here, as ANT+ gives volts only.
- `d905000b-90aa-4c7c-b036-1e01fb8eb7ee` and `d9050054-90aa-4c7c-b036-1e01fb8eb7ee` notify at each shift, but the value is a single `ff` (over 5,000 notifications). Reading them gives 36 to 40 bytes that differ at every read [M]: encrypted above Bluetooth, with keys that only SRAM's own app has [I].
