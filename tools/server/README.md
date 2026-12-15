# server: logs, routes and updates without a cable (optional)

You do not need this. With a laptop and a cable everything works: [WITHOUT-A-SERVER.md](../../WITHOUT-A-SERVER.md). This
is for somebody with a computer that is always on, who wants rides to arrive by themselves.

The Karoo and the server never talk to each other. Both talk to a bucket at Backblaze B2 over the internet:

- The Karoo uploads new pieces of its logs, encrypted for the server, whenever it has Wi-Fi and is not moving. The
  server fetches them every few minutes, appends them to the log and deletes them from the bucket.
- The server puts routes, workouts, the FTP and new builds of the app there, encrypted for the Karoo and signed. The
  Karoo takes only what the server has signed, and nothing older than what it has.

So no port has to be open at home, and Backblaze sees sizes and times but no content. This does not upload to Strava;
run `tools/ride/ride.py` on the server's logs for that.

Tested: the programs here with their tests on Linux, and the wire format against the app's own code. The same design
has been in daily use on one Karoo; this cleaned-up version has not run against the real B2 or a real Karoo yet.

## Set-up

You need Linux or macOS, Python 3.9 or newer, `openssl`, and a Backblaze account (a year of rides is well under a
gigabyte).

1. Make a **private** bucket and three application keys restricted to it:

   | Key | Access | File name prefix |
   | --- | --- | --- |
   | `device_key` | write only | none |
   | `device_read_key` | read only | `out/` |
   | `server_key` | read and write | none |

2. Copy `config.example.json` to `~/.config/karoo-server/config.json`, fill it in, and `chmod 600` it. Type the keys in
   yourself; do not paste them into a chat.
3. Put the Karoo on the cable, with the app installed, and run `python3 tools/server/server.py setup`. The first time it
   ends with a request to restart the app, because the Karoo makes its own key then. Run it once more after that.
4. `python3 tools/server/server.py run` makes one pass. `status` shows it again.
5. Run it every five minutes: cron, or the example in `systemd/`.

The configuration:

| Field | |
| --- | --- |
| `bucket` and the three keys | from Backblaze |
| `rides` | logs go to `raw/` in it, so `tools/ride/ride.py --rides <this folder>` works on them |
| `routes` | a folder of files from `tools/mapdata/build_route.py`. Take one out and it disappears from the Karoo. `"starred": true` in a file lists it first |
| `workouts` | a folder of [workout files](../../docs/workouts-format.md). Those planned from yesterday to two weeks ahead are sent |
| `ftp` | watts, or null to leave it as it is in the app |
| `build_tools` | Android's build-tools folder, if it is not found by itself |

Another place for all this: the environment variable `KAROO_SERVER_HOME`.

### App updates

    eval "$(./dev env)" && ./gradlew assembleRelease
    python3 tools/server/server.py offer app/build/outputs/apk/release/app-release.apk

The version code is the number of commits, so commit first. The build must be signed with the same key as the installed
one, which is the case when it is built on the same computer; Android refuses any other. The Karoo installs it by itself
when it is asleep, no ride is open, and it has 30 % battery or is charging. It tries each version code once. If a build
does not start, the cable is the way back: `./dev install`.

## When something is wrong

An object that does not fit stays in the bucket and is named in `status`.

| Word | Meaning |
| --- | --- |
| `gap` | an earlier piece is missing. Fetch the log with `ride.py pull` into the same folder; the next pass goes on from there |
| `different_content` | other bytes than the log here has at that place. Nothing was overwritten; compare by hand |
| `bad_...`, `not_a_chunk`, `unknown_version`, `header_mismatch`, `too_big`, `unexpected_object` | not something this Karoo sends with the present keys. Delete it in Backblaze's web page |
| `delete_failed` | made up for in the next pass |
| `folder_full`, `too_many_objects` | a limit in `fetch.py` |
| `not_sent` | these route or workout files could not be read |
| `bucket` | Backblaze did not answer, or refused a key |

A lost piece repairs itself in most cases: the server publishes how many bytes of each log it has, and the Karoo sends a
log again from there when that is still short half an hour after the upload, three times at most.

**A lost Karoo.** Whoever gets a shell on it can read its two keys. They can write to the bucket, delete from it and
fetch `out/`, which is encrypted to a key that does not leave the Karoo. They cannot read rides or sign anything.
Delete both device keys at Backblaze.

**A lost server key** (`server_private.pem`). Delete it, run `setup`, restart the app. What was still in the bucket is
lost there; fetch it by cable.

## Wire format, version 1

The app's side is `DropWire` in `Drop.kt`, `DropInbox.kt` and `Ota.kt`. Integers are big-endian.

### Karoo to server: `in/<log name>/<start>-<end>`

Offsets in the name have 12 digits. `end` is exclusive. One object is one range of one log, at most 1 MiB of text.

| Bytes | Content |
| --- | --- |
| 4 | `KDRP` |
| 1 | version, 1 |
| 1 | N, 1 to 64 |
| N | log name, ASCII |
| 8, 8 | start, end |
| 2 | W (384 for RSA-3072) |
| W | RSA-OAEP (SHA-256, MGF1-SHA-256, no label), server's key, of: AES key (32), MAC key (32) |
| 16 | IV |
| ... | AES-256-CBC with PKCS#7 padding of the zlib stream of the text |
| 32 | HMAC-SHA-256 with the MAC key over everything before it |

Both keys and the IV are random for each object. The MAC ties name, offsets and content together. It does not prove that
the Karoo made the object: anybody with the server's public key can make one. So what comes out is still data from
outside.

### Server to Karoo: `out/manifest` and `out/c/<first 40 hex digits of the object's sha256>`

| Bytes | Content |
| --- | --- |
| 4 | `KDRO` |
| 1 | version, 1 |
| 1 | N |
| N | role, ASCII, `[a-z0-9_./-]`, up to 64 |
| 8 | length of the content, at most 8 MiB |
| 2 | W |
| W | RSA-OAEP (SHA-256, **MGF1-SHA-1**, no label), Karoo's key, of: AES key (32), MAC key (32) |
| 16 | IV |
| 4 | C |
| C | AES-256-CBC with PKCS#7 padding of the zlib stream of the content |
| 32 | HMAC-SHA-256 with the MAC key over everything before it |
| 2 | S (384) |
| S | RSA-PSS (SHA-256, MGF1-SHA-256, salt 32), server's key, over everything before S |

MGF1-SHA-1 in this direction because Android 12's keystore does OAEP with SHA-256 in no other combination.

The manifest, role `manifest`:

    {"format": 1, "seq": 1900000000000, "time_ms": 1900000000000,
     "objects": [{"name": "routes.json", "object": "out/c/...", "sha256": "...", "size": 1234}],
     "workouts": [{"id", "file", "planned_date", "name", "kind", "duration_s", "tss", "if"}]}

`sha256` and `size` are those of the stored object. At most 1000 objects. `seq` is the larger of the last one plus one
and the clock in ms. The Karoo checks the signature, refuses a lower `seq`, fetches what it does not have, compares
hashes, and then switches to the new set in one step.

| Role | Content |
| --- | --- |
| `routes.json` | `{"routes": [{id, name, starred, added, type, distance_m, climb_m, start, points, cues, time_s, time_low_s, time_high_s, rough}]}` |
| `route/<id>.json` | `{id, name, points, cues, time_s, km_s}`, see [tools/mapdata](../mapdata/README.md) |
| `workout/<id>.json` | [docs/workouts-format.md](../../docs/workouts-format.md) |
| `settings.json` | `{"ftp": 250}` or `{}` |
| `ack.json` | `{"logs": {"<log name>": <bytes here>}}`, the newest 400 |
| `app.json`, `app.apk` | `{version_code, commit, sha256, size}` of the APK, and the APK |

### On the Karoo

`files/drop.json` in the app's folder switches it all on: `format`, `bucket`, `authorizeUrl`, `keyId`, `applicationKey`,
`readKeyId`, `readApplicationKey`, `publicKey` (the server's, PEM). Without that file the app does not use the network
for this at all. It writes its own public key to `files/drop_device_public.pem`.

## Files

`server.py` is the command, `fetch.py` takes logs in, `publish.py` sends things out, `ota.py` checks builds, `wire.py` is
the format, `b2.py` the bucket. The tests make their own keys and use no network:

    cd tools/server
    python3 -m unittest
