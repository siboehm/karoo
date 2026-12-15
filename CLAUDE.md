# Ride computer for the Hammerhead Karoo 3

An Android app (Kotlin, Compose) that takes the place of Hammerhead's software on a Karoo 3. You are probably here
because your user wants it on theirs. There is no settings screen: you change the code, build, and install over USB.

Read first: this file, then `app/src/main/java/dev/karooride/Setup.kt`. The notes in `docs/` say how each device behaves
on the air. Comments in the code give the reason for each odd-looking number; read them before you change one.

## First time, step by step

Ask your user which sensors, bikes and gears they have, their FTP and heart rate zones. Then:

1. `./dev setup` checks the computer (JDK 21, Android SDK, adb, Python) and says how to get what is missing. Run it
   until it says "Ready". On Windows run everything from Git Bash.
2. Switch USB debugging on (see "The Karoo") and plug it in. `./dev adb devices` must list it as `device`.
3. `./dev install`, then `./dev grant`. **Changes the Karoo:** an app and its permissions. Undo: "Going back".
4. For ANT+ and Bluetooth to work, two of Hammerhead's services have to go: see "Services in the way". **Changes the
   Karoo.** Ask before you do it: Hammerhead's own ride app no longer works properly afterwards.
5. `./dev sensors` with the sensors awake. Put the addresses and numbers into `Setup.kt`. Leave out what is not there:
   an unset sensor is never searched for and never shown as lost.
6. `./dev install` again. `./dev screen` takes a screenshot; look at it.
7. `./dev map` gives the app a map (Hammerhead's own, if a region is downloaded there). Optional.
8. If it should come up by itself after switching on: "The home screen".
9. A short ride close to home before anything longer. Then `./dev pull`, and read the log.

`./dev pull` and `./dev route` are explained in [WITHOUT-A-SERVER.md](WITHOUT-A-SERVER.md).

## The loop

    ./dev test                  all unit tests, no Karoo needed
    ./dev shots                 draw the pages to shots/*.png, no Karoo needed
    ./dev install               check Setup.kt, build the release APK, install, start
    ./dev screen                screenshot of the real thing (shots/device/)
    ./dev tap X Y | key CODE    press something
    ./dev rlog 100              the end of the raw ride log: what the app and the sensors are doing
    ./dev log                   Android's log of the app
    ./dev route F | workout F   put a route or a workout on the Karoo
    ./dev adb ...               anything else

After a change: run the tests, draw the pages and look at the pictures, then install. Ask before `install`
if your user may be about to ride. The version code is the number of git commits; Android refuses to go back to a lower
one, so commit your changes and do not rewrite history.

A release build is the one to judge speed by. A debug build takes up to half a second to change page.

Ride without riding: with a route chosen,

    ./dev adb shell "echo 8 > /sdcard/Android/data/dev.karooride/files/sim"      # metres per second
    ./dev adb shell am force-stop dev.karooride && ./dev adb shell am start -n dev.karooride/.MainActivity

invents a ride along it. Delete the file and restart afterwards. The log says SIMULATION.

## Screenshots

`ScreenshotTest` draws every page with invented data on a public road and puts a selection into `shots/`, the rest into
`app/build/shots/`. With a mapsforge file in `mapcache/` the roads are drawn under the route; without one the map page
shows only the route. Any `.map` file of the region works,
for example from <https://download.mapsforge.org>.

## How it is built

`RideService` is the app: a foreground service that owns the sensors, the recorder and the ride. Once a second it
builds a `RideState` and publishes it in `Live`; the pages only draw that.

| To change | Look in |
| --- | --- |
| Sensors, bikes, FTP, zones | `Setup.kt` (types in `RideSetup.kt`) |
| The data page | `ui/DataPage.kt` |
| Map, climb, workout, trainer pages | `ui/MapPage.kt`, `ClimbPage.kt`, `WorkoutUi.kt`, `IndoorUi.kt` |
| Top bar, radar lane, sizes, zone colours | `ui/Kit.kt`, `ui/Theme.kt` |
| Menu, route and workout lists, end of ride | `ui/Menu.kt`, `ui/EndPage.kt` |
| Buttons | `MainActivity.kt` (`onKeyDown`, `onKeyUp`) |
| Sounds | `Sounds.kt` (which), `Beeper.kt` (how) |
| Speed, distance, ascent, gradient, average power | `Engine.kt` |
| When a ride starts, pauses, ends; sleep; power off | `RideService.kt`, `MotionWake.kt`, `PowerOff.kt` |
| Bluetooth sensors, scanning, reconnecting | `Sensors.kt`, `BleHealth.kt`, `Di2Ble.kt`, `Radar.kt`, `Light.kt` |
| ANT+ channels, power, gears, trainer | `AntDebug.kt` (the radio), `AntPower.kt`, `Gears.kt`, `Trainer.kt`, `LightNet.kt` |
| Routes, turns, climbs | `Route.kt`, `Routes.kt`, `Climbs.kt` |
| Workouts | `Workouts.kt`, `WorkoutEngine.kt`, [docs/workouts-format.md](docs/workouts-format.md) |
| Night colours, brightness | `Sun.kt`, `Backlight.kt` |
| The optional server | `Drop.kt`, `DropInbox.kt`, `Ota.kt`, `Sync.kt`, [tools/server](tools/server/README.md) |

Logic that decides something sits in plain classes without Android in them, so that a JVM test can run it. Keep it so.
Without its configuration file the server part does nothing and shows nothing.

Outside the app: `tools/ride` (logs to TCX and Strava), `tools/mapdata` (GPX to route) and `tools/radar`.

## Using it

- **Top left, top right:** previous and next page. Data, Map, Climb; on the trainer its own pages. In an indoor workout
  the same two buttons change the intensity on the first page.
- **Bottom right:** held for one second: the menu (route, workout, sound, continue last ride, end ride). Pressed
  shortly: start the interval that is waiting, or zoom on the map. In the menu: choose.
- **Bottom left:** on the map, heading up or north up. On the trainer: next page. In the menu: back.
- Recording has no button. A ride begins when you move and ends with END RIDE, or after two hours of standing.
- After 15 minutes without movement the Karoo sleeps. With the power-off permission it switches off a minute later if
  no ride is open and it is not on the cable. In an open ride it wakes when the bike moves.

## The Karoo

Android 12, 480 x 800, no loudspeaker (a beeper), four buttons and power. More in [docs/karoo-3.md](docs/karoo-3.md).

**USB debugging** is switched on as on any Android device: Settings, About, tap the build number seven times, then
Developer options, USB debugging. The Karoo asks once whether to trust the computer. (The menu names are from Android in
general and may differ.)

**Permissions.** `./dev grant` gives location, Bluetooth, "display over other apps" (the app comes back to the front by
itself), an exception from battery saving, and `org.codeaurora.permission.POWER_OFF_ALARM`, with which the app can switch
the Karoo off. Without that one everything else works, but the Karoo stays on when it sleeps, and that costs a good part
of the battery in a night. To take it away:

    ./dev adb shell pm revoke dev.karooride org.codeaurora.permission.POWER_OFF_ALARM

### Services in the way

**Changes the Karoo.** Each stays off until it is enabled again, also after a restart.

| Package | Why |
| --- | --- |
| `io.hammerhead.sensorservice` | switches Bluetooth off a second after it was switched on |
| `io.hammerhead.phoneservice` | resets the ANT+ radio every 30 seconds |

    ./dev adb shell pm list packages -d                                              # note what is disabled already
    ./dev adb shell pm disable-user --user 0 io.hammerhead.sensorservice
    ./dev adb shell pm disable-user --user 0 io.hammerhead.phoneservice
    ./dev adb shell svc bluetooth enable

    ./dev adb shell pm enable io.hammerhead.sensorservice                             # undo
    ./dev adb shell pm enable io.hammerhead.phoneservice

Stop there unless something is measurably wrong. Other Hammerhead services may retry without end and keep a processor
core busy (`./dev adb shell top`); docs/karoo-3.md says which, and what went wrong when they were switched off. Never
disable `io.hammerhead.hal`: the beeper, and probably the radio, go through it. Do not disable `loggingservice`.

### The home screen

**Changes the Karoo.** Makes this app what comes up after switching on. Write down the present one first:

    ./dev adb shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME
    ./dev adb shell cmd package set-home-activity dev.karooride/.MainActivity
    ./dev adb shell cmd package set-home-activity <what the first command printed>    # undo

While it is the home screen, Android's settings open with `./dev adb shell am start -a android.settings.SETTINGS`.

### Going back

In this order: `./dev pull` (the rides are deleted with the app), set the old home screen, enable the services, then
`./dev adb uninstall dev.karooride`. Restart the Karoo.

## Rules worth keeping

- **The raw log is the ride.** Every value a sensor sends is written down with its time before anything is calculated
  from it, and is on the disk within a second or so. The ride file is made from it later, so a wrong calculation can be put right afterwards.
  Never let an error on a page or in a calculation stop the recording.
- **Big enough to read while riding.** No number that is needed on the bike is under 56 px high (`READ_MIN` in `Kit.kt`).
  If it does not fit, show less. Do not let the meaning depend on a small label.
- **One place, one meaning.** A reading stays where it is and does not turn into another one. A sensor that has dropped
  out shows a dash, not a zero and not its last value.
- **Nothing moves when an alert appears.** The radar has its own lane and the top bar's colour, whether or not a car is
  there. `ScreenshotTest.radarMovesNothing` checks it.
- **Missing is not lost.** Red is for what was there on this ride and has gone.
- **Scan little.** Constant Bluetooth scanning delayed the sensors' data by up to a minute and a half. Keep the budget
  in `Sensors.kt`.
- **Keep the main thread free.** ANT+ calls can block for seconds and have their own thread.
- The radar and the turn cues are a help. Nothing here is a safety device.

## The log

`/sdcard/Android/data/dev.karooride/files/rides/ride-<start>.log`, one event in a line:

    <unix milliseconds> <kind> <rest>

`gps`, `baro`, `hr`, `power`, `radar` are what the sensors sent, mostly as raw bytes. `ui`, `route`, `wo`, `sound`,
`gear`, `motion`, `sleep`, `wake`, `ride` are what the app did. `err` is where to begin when something is wrong.
Find where a kind is written by searching for `Recorder.rec("<kind>`. The log holds positions: it is private, and
`rides/` is in `.gitignore`. So is everything else personal except `Setup.kt`, which holds sensor addresses: think about
that before pushing your copy to a public place.
