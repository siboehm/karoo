# Favero Assioma PRO MX and Assioma Duo: ANT+ and Bluetooth behaviour

Marks: **[M]** measured here (one pair of each, ride logs), **[P]** public, **[I]** inferred. Device number 12345 in examples is made up; serials are left out.

Code: `AntPower.kt` (ANT+), `BleHealth.kt` (Bluetooth).

## Short version

- Assioma PRO MX pedals on firmware 7.330 went silent for 70 to 100 s in the middle of a climb, several times. It looks like a Bluetooth dropout. It is a **restart of the pedal**: ANT+ was silent for the same time, and the crank count began again from zero.
- A later ride on firmware 7.540, over ANT+ only, had none. That proves little: two things were changed at once, and one ride without a dropout was about as likely as not anyway.
- The Bluetooth battery level of **80 % right after a wake is a placeholder**. Read it again later.

## What they send [M]

Both models broadcast ANT+ and Bluetooth at the same time.

| | PRO MX (single-sided here) | Duo |
| --- | --- | --- |
| Bluetooth name | `AssiomaPRO12345U` | `ASSIOMA12345L` |
| Bluetooth service | `1818`, measurement `2a63`, flags `0x0020` | same, flags `0x0023` |
| ANT+ | device type 11, period 8182, RF 57, 4.005 messages/s | same |
| ANT+ device number | the number in the Bluetooth name | same |
| ANT+ pages seen | 0x10, 0x13, 0x50, 0x51, 0x52 | also 0x12 (crank torque) |
| Page 0x50 | `50 ff ff 07 07 01 15 00`: manufacturer 263, model 21 | `50 ff ff 04 07 01 0c 00`: model 12 |
| Page 0x51, bytes 2 and 3 | `1e 49` = 7.330, `28 4b` = 7.540 | `28 3e` = 6.240 |

Version = (byte 3 x 100 + byte 2) / 1000.

**Open the channel with the device number, not a wildcard.** Smart trainers also send device type 11 (a Wahoo KICKR CORE sends 11 and 17 under one number [M]), and so do the pedals of the rider beside you.

### Page 0x10, power only

    10 2a ff 5a 10 27 c8 00
     |  |     |  |     +---- power, watts, little-endian: 200
     |  |     |  +---------- accumulated power, watts, 16 bits
     |  |     +------------- cadence, rpm: 90 (ff: none)
     |  +------------------- event count
     +---------------------- page

(Invented values, real layout.) Standard ANT+ bike power profile; see [thisisant.com](https://www.thisisant.com/developer/ant-plus/device-profiles).

## The minute-long dropouts

All on PRO MX, firmware 7.330, with a Bluetooth link [M]:

| | Time between two measurements | Crank count before and after |
| --- | --- | --- |
| 1 | 74.4 s | 1193 to 2 |
| 2 | 100.5 s | 4834 to 4 |
| 3 | 75.4 s | 1250 to 0 |
| 4 | 73.5 s | 2339 to 1 |

Four in about 7.2 hours of pedalling. A fifth restart came while standing still.

- The notifications are complete until they stop. About 6 s later Android reports the link lost with status 8 (timeout).
- On the fourth an ANT+ channel to the same pedals was open beside Bluetooth. It received **0 messages for the whole gap** and came back at the same moment.
- The crank count in `2a63` starts again at 0. This is not an effect of the new connection: when the app closed and reopened the link itself (38 s), the count went on from where it was. It also starts at 0 after normal sleep.

So the pedal restarts, or at least switches both radios off and loses its counters. The cause is not known. Nothing the receiver does shortens it: scan for the pedals' return and reconnect.

Detecting it: gap over 20 s **and** a crank count lower than before. A reception loss shows a higher one.

### After the change to firmware 7.540 and ANT+ only

One ride of 1.2 hours of pedalling: no dropout while riding [M]. Two things had been changed together, the firmware and the missing Bluetooth link, so even a longer series would not say which of them helped. At the earlier rate 0.7 dropouts were to be expected, so a clean ride had a chance of about one half anyway [I].

### Similar reports [P]

- [TrainerRoad forum: short dropouts with Assioma](https://www.trainerroad.com/forum/t/favero-assioma-short-1sec-dropouts/56420). Seconds, not minutes, and Duo; for some ANT+ ended it.
- [Garmin forum: Edge 1050, frequent disconnects from Assioma](https://forums.garmin.com/sports-fitness/cycling/f/edge-1050/396219/frequent-disconnects-from-assioma-power-meter).

These were found by search and read only in excerpts; whether it is the same fault is open.

### The Duo is different [M]

- Over Bluetooth: no gap above 8 s in the logs.
- Over ANT+ only: one ride of 2.2 hours without a loss; one of 2.9 hours with a cluster of short losses within three minutes, the longest silence 10 s. The crank count went on through it, so the pedals ran and the messages were lost on the way. Cause unknown.

## Battery

### Bluetooth `2a19`: the placeholder [M]

After each wake or restart the PRO MX answers the first read with **80 %**. A later read gives the true value (64 to 74 % in these logs). The earliest true value came 28 s later; once a read ten minutes later still said 80. Do not show the first 80.

The Duo says 100 on the first read and 97 to 99 later. Perhaps the same thing, perhaps true.

### ANT+ page 0x52 [M]

Voltage and a status, no percentage.

    52 ff 01 00 00 00 fa b3     status 3 (ok),   3 + 0xfa/256 = 3.98 V
    52 ff 01 20 f1 00 33 a4     status 2 (good), 4 + 0x33/256 = 4.20 V

Byte 7: bits 4 to 6 the status (1 new, 2 good, 3 ok, 4 low, 5 critical), low nibble whole volts; byte 6 the fraction. The first example came while Bluetooth said 73 to 74 %. Near full the voltage says little: the Duo showed 4.20 V for whole rides.

The page comes rarely, about every 30 s [I]. Keep the last one.

## Coasting over ANT+: the two models differ [M]

- **PRO MX**: a new event each second, also with still cranks, then with 0 W and 0 rpm.
- **Duo**: a new event per crank turn. With still cranks it **repeats the last message**, with the last watts and the same event count, for as long as you coast (83 messages with one event in 61 s, for example).

So power must not be taken from a message whose event count has not changed. This app shows 0 W once a count has been repeated for 3.5 s. Only the absence of messages means no signal.

## ANT+ against Bluetooth [M]

With both open: 98 to 99 % of the ANT+ readings are found in the Bluetooth stream within 1.5 s, with the same watts. ANT+ is 0.3 to 0.7 s earlier. On a ride 3.4 to 3.8 of the 4 messages a second arrive; as messages repeat events, few events are lost.

ANT+ also has no link to set up, lose or share: any number of receivers can listen.

## Firmware

Updates go through Favero's app over Bluetooth. Version 7.540 was first seen here after the last dropout. Public report on that generation: [DC Rainmaker, longer battery life by firmware update](https://www.dcrainmaker.com/2026/02/favero-doubles-power-meter-pedal-battery-life-via-firmware-update.html).
