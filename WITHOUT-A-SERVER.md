# Living with a laptop only

You need no server. The Karoo works by itself on a ride. You plug it into your laptop for four things: to install the app,
to update it, to get rides off it, and to put routes on it.

Run the commands in this folder. On Windows use Git Bash, and `py` instead of `python3`.

## What exists

**Install and update.** Plug the Karoo in.

    ./dev install

The same command updates the app later. Your rides and routes stay. Always build on the same laptop: the app is signed
with a key that is made there, and Android refuses an update signed with another one. Then you would have to uninstall
the app, and that deletes the rides on the Karoo. So pull your rides first, and keep a copy of `~/.android/debug.keystore`.

**Rides to Strava.** Press END RIDE when you are done. Later, with the Karoo plugged in:

    python3 tools/ride/ride.py pull
    python3 tools/ride/ride.py list
    python3 tools/ride/ride.py upload last

The first time, run `python3 tools/ride/ride.py auth` before the upload. It connects your own Strava API application.
[tools/ride/README.md](tools/ride/README.md) explains how, and what happens when an upload goes wrong. If you do not want
that, `ride.py tcx last` writes a file that you can drop on Strava's upload page.

Nothing is uploaded unless you say so, and no ride is sent twice. The rides stay on the Karoo until you delete them.

**Routes.** Export the route as a GPX file from Strava, Komoot or wherever you planned it.

    python3 tools/mapdata/build_route.py loop.gpx --cues
    ./dev route loop.json

Then choose it in the Karoo's menu. `--cues` adds the turns and needs internet the first time in an area.

**Workouts.** `./dev workout file.json`. The format is in [docs/workouts-format.md](docs/workouts-format.md).

## What does not exist: upload straight from the Karoo

This is a sketch. **None of it is built.** The Karoo has Wi-Fi, so the app could send a finished ride to Strava without a
laptop or a server. Your Claude can build it from these notes. The facts about Strava's API are also at the top of
`tools/ride/strava.py`, which does the same thing on a laptop.

1. **Permission.** Strava wants a login in a browser once. Do it on the laptop, as `ride.py auth` does: your own API
   application, scope `activity:write`. Then copy client id, client secret and refresh token to the Karoo over the cable,
   into a file in the app's folder.
2. **Where the token lives.** The app reads that file once, moves the content into its private storage, encrypted with a
   key from the Android Keystore, and deletes the file. Never write a token to the ride log. Whoever has the Karoo
   unlocked can upload to your account; you can end that in Strava's settings.
3. **Refresh.** An access token lasts six hours. `POST https://www.strava.com/oauth/token` with
   `grant_type=refresh_token` gives a new one. The answer can hold a new refresh token, and then the old one is dead. Save it
   before using it. For the same reason the laptop and the Karoo should not share tokens: let one of them do the uploads.
4. **The file.** The app writes only the raw log. It would need `tools/ride/ridelog.py` and `tcx.py` in Kotlin: cut the
   ride out of the log, write a TCX.
5. **Upload.** `POST https://www.strava.com/api/v3/uploads`, as a form with `file`, `data_type=tcx`, `sport_type` and an
   `external_id` made from the ride's start. The answer is an upload id, not yet an activity.
6. **Result.** `GET /api/v3/uploads/<id>` every two seconds or so until there is an `activity_id` or an `error`. It
   usually takes a few seconds.
7. **When.** After END RIDE, once Wi-Fi is there. Never while moving. If there is no Wi-Fi, again at the next start, on
   waking, or when a network appears. A ride can be continued from the menu after END RIDE, so wait some minutes, or
   until the Karoo goes to sleep. Afterwards it is too late to add to it.
8. **Never twice.** Keep a list of rides and their state in the app's storage. Write "sending" and flush it *before* the
   request goes out. No connection: take it back and try later. The request went out and no answer came: mark it "unknown",
   show it, and do not send again by yourself. A refusal (4xx) created nothing. Rides that overlap in time are the same
   ride. Do not rely on Strava to find duplicates: it does not say how it does that.
9. **Where in the app.** `RideService.endRide` is the place where a ride is over. It ends with a call to `Drop.request`, which
   belongs to the optional server. `Drop.kt` is the pattern to copy: a background thread, a wake lock with a time limit,
   waiting for Wi-Fi, stopping when the bike moves. It does nothing without its configuration, so make this a class of its
   own beside it. A line in the menu should say: sent, waiting, or look on Strava.

Try it first against a pretend Strava on your laptop, as `tools/ride/test_ride.py` does.

## If you do want a server

There is one in [tools/server](tools/server/README.md): rides, routes and app updates go through an encrypted bucket. It
needs a computer that is always on.
