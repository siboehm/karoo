# Hammerhead Karoo 3 as a target for your own Android app

What an app that replaces Hammerhead's ride app runs into. Marks: **[M]** measured here (one device, 2026 software), **[P]** public, **[I]** inferred. If you only want to add a data field to the stock app, use the official [karoo-ext](https://github.com/hammerheadnav/karoo-ext) instead.

Steps marked **CHANGES THE DEVICE** switch parts of the stock software off. The undo is given with each. All of them are per-user settings made over adb; no root, no unlocking.

## The device [M]

| | |
| --- | --- |
| System | Android 12, Qualcomm QCS2290, sideloading and adb work |
| Screen | 480 x 800, touch |
| Sound | a beeper, no loudspeaker |
| ANT | a separate Nordic nRF52833 behind a vendor HAL |
| Battery | 2,818 mAh by its own gauge |
| Light sensor | `ltrx130a`, on change only; reads about 1/5 to 1/10 of the real lux behind the glass |

Screenshots over adb are black while the screen is off: `adb shell input keyevent KEYCODE_WAKEUP` first.

### Buttons

Ordinary key events, to be handled in `onKeyDown` or `dispatchKeyEvent` [M]:

| Button | Key code | Scan code |
| --- | --- | --- |
| top left | `KEYCODE_NAVIGATE_PREVIOUS` | 223 |
| top right | `KEYCODE_NAVIGATE_NEXT` | 103 |
| bottom left | `KEYCODE_BACK` | 353 |
| bottom right | `KEYCODE_NAVIGATE_IN` | 108 |
| power | `KEYCODE_POWER` (the system's) | |

## ANT+

The ANT Radio Service is there, and the public library [android_antlib](https://github.com/ant-wireless/ANT-Android-SDKs) 4-16-0 works [M].

- **No channels at first.** The first query after binding the service nearly always says 0 channels (286 of 294 times). Ask again after about 5 s: 15 channels.
- **No channels at all.** `io.hammerhead.phoneservice` resets the Nordic radio every 30 s. While it runs, channels vanish under you. **CHANGES THE DEVICE** (phone notifications on the Karoo stop, presumably):

      adb shell pm disable-user --user 0 io.hammerhead.phoneservice
      adb shell pm enable io.hammerhead.phoneservice                  # undo

- **The ANT+ network.** The service knows ANT+ as a predefined network (raw value 1) which the public library's enum does not list. The app asks for it through the library's own communicator object, by reflection; see `AntDebug.kt`. No key is needed in the app.
- **Private networks.** RF 57 is refused with `INVALID_REQUEST`; 50, 64 and 66 are accepted. So no Shimano Di2 over ANT ([shimano-di2.md](shimano-di2.md)).
- A search times out after 25 s and closes the channel. Open it again.
- Each call blocks, 1 to 3 s at worst. Keep ANT on its own thread.

## Beeper [M]

Two ways, both without a special permission.

1. **karoo-ext**: bind `io.hammerhead.appstore/.service.AppStoreService` with the action `KarooSystem` and dispatch `PlayBeepPattern`. Needs the stock app store service running.
2. **The HAL service directly**: bind `io.hammerhead.hal/.HIDLTranslationService` with the action `io.hammerhead.hal.IPhoneROMController` (exported). Binder transaction 14, interface token `io.hammerhead.hal.service.IPhoneROMController` (with `.service`, unlike the action), one argument: a typed list of tones, each (non-null marker 1, frequency in Hz, duration in ms); frequency 0 is a pause. See `Beeper.kt`.

This app uses the second, with about 540 sounds logged as sent on rides and the app store service switched off. On Android 11 and later both packages need a `<queries>` entry in the manifest.

## Power off from an app [M]

Android gives a normal app no way to do it. On this device Qualcomm's power-off-alarm package does.

**CHANGES THE DEVICE** (a permission for your app):

    adb shell pm grant <your.package> org.codeaurora.permission.POWER_OFF_ALARM
    adb shell pm revoke <your.package> org.codeaurora.permission.POWER_OFF_ALARM    # undo

Declare the permission in the manifest too. Then:

1. Start the activity with the action `org.codeaurora.poweroffalarm.action.POWER_OFF_ALARM_DIALOG` (package `com.qualcomm.qti.poweroffalarm`).
2. About 2 s later send the broadcast `org.codeaurora.poweroffalarm.action.ALARM_POWER_OFF` to its receiver `PowerOffAlarmDialog$ShutDownReceiver`.

The device is off about 4 s later. The broadcast without the activity does nothing: the receiver then tries to start an activity from the background, which Android refuses. See `PowerOff.kt`.

The stock software powers the device off by itself after a ride: an alarm is set for 10 minutes once the ride has ended and the screen is off; off came after 22 minutes here. It learns of a ride from the broadcasts `io.hammerhead.hx.intent.action.RIDE_START` and `.RIDE_STOP`. An app that replaces the stock one has to send them, or the device may switch off in the middle of a ride. While a ride is on, Wi-Fi stays off.

## Stock services in the way

| Package | What it does to your app [M] |
| --- | --- |
| `io.hammerhead.phoneservice` | resets the ANT radio every 30 s |
| `io.hammerhead.sensorservice` | switches Bluetooth off 1 s after it was switched on |
| `io.hammerhead.appstore` | once took a whole CPU core for nearly all of a 1.7-hour ride |
| `bootstrapservice`, `activityservice`, `loggingservice` | retry without end once others are disabled: together with the media provider 1.6 to 2 cores |

**CHANGES THE DEVICE.** Switching one off, and the undo, for each:

    adb shell pm disable-user --user 0 <package>
    adb shell pm enable <package>

Expect the stock ride app to be unusable with these off [I].

What went wrong on the way [M]:

- Disabling only some of them makes the others loop. After each change watch `adb shell top` for a few minutes.
- The loops write 6 to 12 files a second under `/sdcard/hh-analytics`. The directory entry itself grew to 33 MB, and listing it slowed the media provider.
- With `loggingservice` off, the stock SystemUI plug-in (`io.hammerhead.systemui`) leaked about 1.7 MB a minute until it was killed; Android then disabled parts of it, and the stock idle power-off was gone. Repair: `pm uninstall -k --user 0 io.hammerhead.systemui`, then `cmd package install-existing io.hammerhead.systemui`. If you go this way, you need a power-off of your own (above).
- Effect on the battery: 235 mA mean on a ride with the app store service spinning, 127 mA on the next without it, at similar brightness.

Write down every package you disable. `adb shell pm list packages -d` lists them.

## Sleep and wake

- The device hardly sleeps: 57 to 70 mA with the screen off and the app idle [M]. A night costs a good part of the battery. Powering off is the only real saving.
- The significant-motion sensor (`sns_smd Wakeup`, `TYPE_SIGNIFICANT_MOTION`) wakes the processor and is a good sign that the bike has been taken [M]. It also fires when the device is carried. This app wakes, waits up to a minute for proof of riding (GPS speed, cadence) and sleeps again without it. See `MotionWake.kt`.
- The clock may jump by 5 to 25 s about half a minute after Wi-Fi comes up [M]. Use `SystemClock.elapsedRealtime()` for durations.

## Battery draw [M]

Device flat, one consumer changed at a time, least-squares fit (`PowerBench.kt`). Brightness is the window's `screenBrightness`, 0 to 1.

| State | mA |
| --- | --- |
| Screen off, processor awake, radios idle | 49 |
| Black page, brightness 0.2 | 114 |
| Black page, 0.5 | 154 |
| Black page, 1.0 | 218 |
| White or coloured data page instead of black | +3 |
| Map page | +9 |
| Wi-Fi, connected and idle | +4 (±2) |
| GPS, 1 Hz | not measurable (-2 ±2.5) |
| ANT+, scan or several channels | +2 to 3 (±3) |
| One Bluetooth link with a search | +14 (±4) |
| Bluetooth scan, balanced | +8 (±4) |
| Bluetooth scan, low latency | +43 (±3) |
| CPU, 25 % / 50 % of one core | +6 / +12 |

On rides, everything on: 115 to 160 mA at 0.2, 155 to 170 at 0.4, about 170 to 200 at 0.5 to 0.6. That is 14 to 24 hours from full.

So: the backlight is most of it, then low-latency scanning. GPS and ANT+ are nearly free.

The charge counter moves in steps of 28.2 mAh, about 1 %. Measure over at least half an hour, or average the current gauge, which updates once a second.

## Bluetooth

The controller has no hardware scan filters (`mMaxScanFilters: 0` in `adb shell dumpsys bluetooth_manager`), so every advertisement around you goes through the processor [M]. Failures seen, and what helped:

| Symptom [M] | Remedy |
| --- | --- |
| Two scans through the whole ride, one without a filter: notifications came later and later, from 10 to 94 s late | **A scan budget**: search for a missing sensor hard for 5 minutes, then 20 s in every 5 minutes; low latency for 30 s at most; no scan when nothing is missing. That the scans were the cause is inferred |
| A scan gives nothing once the screen is off | Android suspends unfiltered scans. Filter by address |
| Starting a scan fails with error 2 and blocks 2 s | Off the main thread; back off from 1 to 10 minutes |
| Links that nobody owns; the sensor is "connected" and cannot be found | `BluetoothGatt.close()` **does nothing before the client is registered**. Keep every closed object in a list, close it again every 10 s for 5 minutes, and at once if a callback still comes |
| Direct connect ends with 255 after 30.0 s, or with 62 or 133 at once | Retry: 2 to 30 s apart after a refusal, 30 s to 5 minutes after silence |
| Operations vanish | One GATT operation at a time; the next after the callback of the last |

Switching the adapter off and on takes the ANT channels down too. Keep it as a last resort.

Battery sensors that offer ANT+ are better read that way here: no link, no scan, almost no current.

## Offline maps

The map files that the stock app downloads to `/sdcard/offline` are [mapsforge](https://github.com/mapsforge/mapsforge) files: one per region with roads and trails, one with contour lines [M]. The mapsforge library draws them with your own theme.

An app cannot read them there, not even with the all-files permission. Copy them over adb (`adb pull`, then `adb push`) to your app's own folder, `/sdcard/Android/data/<your.package>/files/maps`. They are Hammerhead's files: for your own device, not for passing on. Free files of the same format are on the mapsforge site.
