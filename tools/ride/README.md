# ride: from the Karoo to Strava with a cable

The app writes every ride as a plain text log. `ride.py` copies the logs over USB, finds the rides in them, writes a TCX
file for each, and sends one to Strava when you say so.

Python 3.9 or newer, nothing to install with pip. macOS and Linux: `python3`. Windows: `py` instead of `python3`.

    python3 tools/ride/ride.py pull             copy new logs from the Karoo
    python3 tools/ride/ride.py list             show the rides, newest last
    python3 tools/ride/ride.py tcx last         write rides/tcx/ride-<id>.tcx
    python3 tools/ride/ride.py auth             once: connect to Strava
    python3 tools/ride/ride.py upload last      send the newest ride

A ride is named by its number in `list` (1 is the newest), by its id, or `last`. Logs and TCX files are kept in `rides/`
in this folder, which is not part of the repository: rides show where you live. `--rides DIR`, before the command,
keeps them somewhere else.

You can also skip `auth` and `upload` and put the TCX file into Strava's upload page, Garmin Connect, intervals.icu or
anything else that takes TCX.

## The cable

1. adb. `./dev setup` says whether it is there. Without the rest of Android's tools, get Android's
   [platform-tools](https://developer.android.com/tools/releases/platform-tools) and unpack them. `ride.py` looks on the
   PATH and where Android's SDK usually is; `pull --adb PATH` names it.
2. USB debugging on the Karoo: open its settings, find the build number under "About", tap it seven times, then switch on
   "USB debugging" in the developer options.
3. Plug it in and confirm the question on its screen. Some cables only charge.

On Windows, if `adb devices` shows nothing, install
[Google's USB driver](https://developer.android.com/studio/run/win-usb).

`pull` only reads (`./dev pull` is the same). It copies logs that are new or have grown, and never replaces a copy here by a shorter or a different
one.

## What counts as a ride

One log can hold several rides, and a ride can go on in the next log. A ride ends at

- END RIDE on the Karoo,
- two hours without moving.

Moving is decided as in the app: a GPS speed above 1 m/s, if the GPS is sure enough of it, because a receiver lying on a
table claims 5 to 9 km/h now and then. On a trainer, or where the GPS has no signal, turning cranks count. Less than ten
seconds of movement on end is nothing. Simulated rides are left out.

The numbers are close to the app's, not equal to them: the app works with what it knows at that second, this program with
the whole ride. Ascent comes from the barometer, in steps of 1.5 m so that noise does not add up. Strava computes its own
numbers.

A ride is **NOT FINISHED** when there was no END RIDE and less than two hours had passed when the Karoo was last read.
`upload` refuses it: the rest would be missing on Strava, and the whole ride could not be sent afterwards. `--unfinished`
sends it all the same.

### Heights

GPS gives the height above a smooth model of the earth, not above the sea. The difference is the same for a whole region:
add about +33 m around New York, about -47 m in central Europe. Tell it with `--sea-level 33` before the
command, or once and for all in the environment variable `KAROO_SEA_LEVEL`. It moves the profile up or down. Ascent
stays the same, and Strava may correct heights anyway.

## Strava

`ride.py auth` asks for the Client ID and Client Secret of an API application of your own:

1. Open <https://www.strava.com/settings/api> and make one. Name and website can be anything. "Authorization Callback
   Domain" must be `localhost`.
2. Copy Client ID and Client Secret into the terminal. The secret does not show while you paste it. Do not paste it into
   a chat with Claude: run `auth` in a terminal yourself.
3. The browser opens. Leave the box about uploading ticked and allow it. It comes back to your own computer.

If the browser is on another machine, use `auth --paste`.

The secret and the tokens are kept in `.karoo-ride/strava.json` in your home folder, readable by you alone (on Windows
the home folder's own permissions do that) and never printed. To end the connection, remove the application under "My
Apps" in Strava's settings and delete the file.

### No ride is sent twice

Strava documents that it refuses duplicates but not what it takes for one, so this program does not count on it. It keeps
a list, `uploads.json`, beside the tokens:

| State | Meaning | Sent again? |
| --- | --- | --- |
| `sending` | written down before the request goes out; it stays only after a crash | no |
| `processing` | Strava has the file and was not done with it | no |
| `uploaded` | on Strava | no |
| `duplicate` | Strava says it is there already, or you did | no |
| `unknown` | the request went out and no clear answer came | no |

- A ride that overlaps one in the list counts as the same ride.
- No connection, or a refusal by Strava: nothing was created, the ride is not in the list, and you can try again.
- `check RIDE` asks Strava about `processing`. For `sending` and `unknown` look on Strava yourself, then say
  `settle RIDE there` or `settle RIDE not-there`. After `not-there` it can be uploaded again.
- A ride you uploaded by hand is not in the list. This program does not know about it.

The activity is visible to whoever your Strava settings say. The title is Strava's. `--sport GravelRide` and the like
set the kind.

On a Mac with Python from python.org the first connection may fail with a certificate error: run "Install
Certificates.command" in the Python folder under Applications.

## Files

`ridelog.py` reads logs and cuts them into rides, `tcx.py` writes the file, `strava.py` talks to Strava, `ride.py` is the
command. Tests, with made-up logs and a pretend Strava on this computer:

    cd tools/ride
    python3 -m unittest
