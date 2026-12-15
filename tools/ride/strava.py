"""Uploads one ride to Strava through its API, once.

What Strava's documentation says (https://developers.strava.com/docs/uploads/ and /authentication/):

- `POST /api/v3/uploads` takes the file and answers with an upload id. The file is processed afterwards; the result
  is read with `GET /api/v3/uploads/<id>`, at most once a second, usually there within a few seconds.
- Both need the scope `activity:write`. An access token lasts six hours; the refresh token gets a new one, and a
  refresh may also replace the refresh token, so what comes back is saved before it is used.
- It does not say what counts as a duplicate. So this program does not rely on Strava to refuse a second copy.

The rules here:

- A ride is written down as "sending" before the request is made. A ride that is written down is never sent again.
- A connection that could not be made sent nothing: the note is taken back and the ride can be tried again.
- A request that went out without a readable answer may have arrived: the ride becomes "unknown" and stays so until
  somebody has looked on Strava.
- A refused request (4xx) created nothing. Only a 401, an expired token, is repeated by itself, once.
- Tokens and the application's secret are kept in one file outside the repo, mode 600, and are never printed.

Python 3.9+, standard library only.
"""
import contextlib
import http.client
import json
import os
import re
import secrets
import ssl
import time
import urllib.parse

SITE = "https://www.strava.com"
SCOPE = "activity:write"
POLL_WAITS_S = (2, 2, 2, 3, 3, 5, 5, 8)
USER_AGENT = "karoo-ride-uploader"


def home():
    """Where the tokens and the list of uploads are kept: outside the repo, so that neither can be committed and a
    fresh clone does not forget what was uploaded."""
    return os.environ.get("KAROO_RIDE_HOME") or os.path.join(os.path.expanduser("~"), ".karoo-ride")


class Problem(Exception):
    """Something to tell the person, in plain words. Never holds a token."""


class NotSent(Exception):
    """No connection was made: nothing left this computer."""


class Lost(Exception):
    """The request went out, or partly, and no answer came back."""


# ---- files ----

def save_json(path, data):
    """Writes a file readable by its owner only, in one step. (Windows has no file modes; there the file is
    protected by being in the user's own folder.)"""
    os.makedirs(os.path.dirname(path), mode=0o700, exist_ok=True)
    part = path + ".part"
    with contextlib.suppress(FileNotFoundError):
        os.remove(part)                              # so that the mode below is the one it gets
    with os.fdopen(os.open(part, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as f:
        json.dump(data, f, indent=1, sort_keys=True)
        f.write("\n")
        f.flush()
        os.fsync(f.fileno())
    os.replace(part, path)


def load_json(path):
    """The file's content, {} when there is none. A damaged file is an error: guessing that nothing was uploaded
    would upload it all again."""
    try:
        with open(path, encoding="utf-8") as f:
            data = json.load(f)
    except FileNotFoundError:
        return {}
    except ValueError:
        data = None
    if not isinstance(data, dict):
        raise Problem("%s cannot be read. Nothing was sent. Repair it or restore it from a backup." % path)
    return data


@contextlib.contextmanager
def locked(directory):
    """One upload at a time: two started together could both find the ride not yet sent."""
    os.makedirs(directory, mode=0o700, exist_ok=True)
    path = os.path.join(directory, "lock")
    try:
        os.close(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600))
    except FileExistsError:
        raise Problem("Another upload is running. If there is none (a crash), delete %s" % path) from None
    try:
        yield
    finally:
        os.remove(path)


class Uploads:
    """The list of what was sent: {ride id: {state, start_ms, end_ms, ...}} in uploads.json.

    States: sending (the request was about to be made, and nothing was noted since: a crash), processing (Strava has
    the file and an upload id), uploaded, duplicate (Strava says it has the ride already), unknown (no answer).
    Every one of them keeps the ride from being sent again."""

    def __init__(self, directory=None):
        self.path = os.path.join(directory or home(), "uploads.json")

    def all(self):
        return load_json(self.path)

    def put(self, ride_id, **entry):
        rides = self.all()
        rides[ride_id] = dict(rides.get(ride_id, {}), **entry)
        save_json(self.path, rides)
        return rides[ride_id]

    def remove(self, ride_id):
        rides = self.all()
        rides.pop(ride_id, None)
        save_json(self.path, rides)

    def covering(self, ride):
        """(id, entry) of an upload that overlaps this ride in time, or None. By time and not by id alone: a ride's
        start can move when an older log turns up later."""
        for ride_id, e in self.all().items():
            if ride_id == ride.id or (e["start_ms"] <= ride.end_ms and ride.start_ms <= e["end_ms"]):
                return ride_id, e
        return None


# ---- HTTP ----

def number(value):
    return value if isinstance(value, int) and not isinstance(value, bool) and value > 0 else None


def said(answer):
    """Strava's own words about an error, shortened and without control characters."""
    words = answer.get("error") or answer.get("message") or ""
    return "".join(c if c.isprintable() else " " for c in str(words))[:300]


def multipart(values, filename, data):
    """(content type, body) of a form with one file."""
    boundary = "----karoo" + secrets.token_hex(16)
    parts = [('--%s\r\nContent-Disposition: form-data; name="%s"\r\n\r\n%s\r\n' % (boundary, k, v)).encode() for k, v in values]
    parts.append(('--%s\r\nContent-Disposition: form-data; name="file"; filename="%s"\r\n'
                  'Content-Type: application/octet-stream\r\n\r\n' % (boundary, filename)).encode())
    return "multipart/form-data; boundary=" + boundary, b"".join(parts) + data + ("\r\n--%s--\r\n" % boundary).encode()


class Strava:
    """Strava as seen with one person's tokens. `site` is changed by the tests only, to a server on localhost."""

    def __init__(self, directory=None, site=SITE, sleep=time.sleep):
        self.directory = directory or home()
        self.token_path = os.path.join(self.directory, "strava.json")
        self.site, self.sleep = site, sleep
        where = urllib.parse.urlsplit(site)
        if site != SITE and where.hostname != "127.0.0.1":
            raise ValueError("tokens go to Strava and nowhere else")
        self._https, self._host, self._port = where.scheme == "https", where.hostname, where.port

    def _request(self, method, path, headers=None, body=None, timeout=60):
        """One request -> (HTTP status, answer as a dict). Connecting is done apart from sending, because only a
        failure of the first kind is sure to have sent nothing."""
        if self._https:
            conn = http.client.HTTPSConnection(self._host, self._port, timeout=timeout, context=ssl.create_default_context())
        else:
            conn = http.client.HTTPConnection(self._host, self._port, timeout=timeout)
        try:
            try:
                conn.connect()
            except ssl.SSLCertVerificationError:
                raise NotSent("this Python cannot check Strava's certificate; on a Mac with Python from python.org, "
                              "run \"Install Certificates.command\" in its Applications folder") from None
            except OSError as e:
                raise NotSent("no connection to Strava (%s)" % type(e).__name__) from None
            try:
                conn.request(method, path, body=body, headers=dict({"Accept": "application/json", "User-Agent": USER_AGENT},
                                                                   **(headers or {})))
                answer = conn.getresponse()
                status, raw = answer.status, answer.read(1 << 20)
            except (OSError, http.client.HTTPException) as e:
                raise Lost(type(e).__name__) from None
        finally:
            conn.close()
        try:
            data = json.loads(raw)
        except ValueError:
            data = None
        return status, data if isinstance(data, dict) else {}

    # -- tokens --

    def authorise_url(self, client_id, redirect, state):
        return self.site + "/oauth/authorize?" + urllib.parse.urlencode(
            {"client_id": client_id, "redirect_uri": redirect, "response_type": "code", "approval_prompt": "force",
             "scope": SCOPE, "state": state})

    def _token_request(self, **form):
        try:
            status, answer = self._request("POST", "/oauth/token", {"Content-Type": "application/x-www-form-urlencoded"},
                                           urllib.parse.urlencode(form).encode(), 30)
        except (NotSent, Lost) as e:
            raise Problem("Strava could not be asked for a token: %s. Nothing was uploaded." % e) from None
        if status != 200 or not answer.get("access_token") or not answer.get("refresh_token"):
            raise Problem("Strava refused to give a token (HTTP %d). Nothing was uploaded. Run: ride.py auth" % status)
        return {k: answer.get(k) for k in ("access_token", "refresh_token", "expires_at")}

    def exchange(self, client_id, client_secret, code, scope):
        """Turns the code from the browser into tokens and saves them."""
        if SCOPE not in re.split(r"[ ,]+", scope):
            raise Problem("Strava did not grant the right to upload. Run auth again and leave the box ticked.")
        got = self._token_request(client_id=client_id, client_secret=client_secret, code=code, grant_type="authorization_code")
        save_json(self.token_path, dict(got, client_id=client_id, client_secret=client_secret))

    def _token(self, renew=False):
        t = load_json(self.token_path)
        if not t.get("refresh_token"):
            raise Problem("Not connected to Strava yet. Run: ride.py auth")
        if renew or not t.get("access_token") or (t.get("expires_at") or 0) - time.time() < 300:
            t.update(self._token_request(client_id=t["client_id"], client_secret=t["client_secret"],
                                         grant_type="refresh_token", refresh_token=t["refresh_token"]))
            save_json(self.token_path, t)
        return t["access_token"]

    def _api(self, method, path, headers=None, body=None):
        """A request with the token; a 401 means it was refused unread, so it is made once more with a new token."""
        token = self._token()
        for attempt in (1, 2):
            status, answer = self._request(method, "/api/v3" + path, dict(headers or {}, Authorization="Bearer " + token), body, 90)
            if status != 401 or attempt == 2:
                return status, answer
            token = self._token(renew=True)

    # -- uploading --

    def upload(self, ride, data, sport, uploads):
        """Sends one ride file and waits for the result. Returns (ok, what to tell the person)."""
        with locked(self.directory):
            before = uploads.covering(ride)
            if before:
                return False, "Not sent: %s" % describe(*before)
            self._token()                            # may ask for a new one; nothing is noted yet if that fails
            external = "karoo-" + ride.id
            values = [("data_type", "tcx"), ("external_id", external), ("sport_type", sport)] + ([("trainer", "1")] if ride.indoor else [])
            content_type, body = multipart(values, external + ".tcx", data)
            uploads.put(ride.id, state="sending", start_ms=ride.start_ms, end_ms=ride.end_ms, at=int(time.time()))
            try:
                status, answer = self._api("POST", "/uploads", {"Content-Type": content_type}, body)
            except (NotSent, Problem) as e:          # Problem: the token was refused, and with it the request
                uploads.remove(ride.id)
                return False, "Not sent: %s" % e
            except Lost as e:
                return False, describe(ride.id, uploads.put(ride.id, state="unknown", why="no answer (%s)" % e))
            if status in (200, 201) and number(answer.get("id")):
                uploads.put(ride.id, state="processing", upload_id=answer["id"])
                return self._result(ride.id, answer, uploads, POLL_WAITS_S)
            if "duplicate" in said(answer):
                return False, describe(ride.id, uploads.put(ride.id, state="duplicate", why=said(answer)))
            if 400 <= status < 500:
                uploads.remove(ride.id)
                hint = {429: " Too many requests: wait 15 minutes.", 401: " Run: ride.py auth", 403: " Run: ride.py auth"}.get(status, "")
                return False, "Strava refused the ride (HTTP %d). Nothing was created. %s%s" % (status, said(answer), hint)
            return False, describe(ride.id, uploads.put(ride.id, state="unknown", why="HTTP %d" % status))

    def check(self, ride_id, uploads):
        """Asks once what became of an upload that was still being processed."""
        with locked(self.directory):
            entry = uploads.all().get(ride_id)
            if entry is None:
                return False, "%s was not uploaded from here." % ride_id
            if entry["state"] != "processing":
                return entry["state"] == "uploaded", describe(ride_id, entry)
            return self._result(ride_id, None, uploads, ())

    def _result(self, ride_id, answer, uploads, waits):
        upload_id, waits = uploads.all()[ride_id]["upload_id"], list(waits)
        while True:
            if answer is not None:
                if number(answer.get("activity_id")):
                    entry = uploads.put(ride_id, state="uploaded", activity_id=answer["activity_id"])
                    return True, describe(ride_id, entry)
                status_text = str(answer.get("status"))
                if "deleted" in status_text:
                    return False, describe(ride_id, uploads.put(ride_id, state="unknown", why="the activity was deleted on Strava"))
                if answer.get("error") or "error" in status_text:
                    if "duplicate" in said(answer):
                        return False, describe(ride_id, uploads.put(ride_id, state="duplicate", why=said(answer)))
                    uploads.remove(ride_id)
                    return False, "Strava could not read the ride. No activity was created. %s" % said(answer)
                if not waits:
                    return False, describe(ride_id, uploads.all()[ride_id])
                self.sleep(waits.pop(0))
            try:
                status, answer = self._api("GET", "/uploads/%d" % upload_id)
            except (NotSent, Lost, Problem):
                status = 0
            if status != 200:
                return False, describe(ride_id, uploads.all()[ride_id])


def describe(ride_id, entry):
    """One line for the person about a ride on the list."""
    state = entry.get("state")
    if state == "uploaded":
        return "%s is on Strava: %s/activities/%d" % (ride_id, SITE, entry["activity_id"])
    if state == "processing":
        return "%s was sent and Strava is still working on it. Ask again later: ride.py check %s" % (ride_id, ride_id)
    if state == "duplicate":
        return "%s is on Strava already, says Strava: %s" % (ride_id, entry.get("why"))
    return ("%s may or may not have reached Strava (%s). It is not sent again. Look at your activities on Strava, then run:\n"
            "  ride.py settle %s there        if it is there\n"
            "  ride.py settle %s not-there    if it is not; after that it can be uploaded again"
            % (ride_id, entry.get("why") or "stopped in the middle of sending", ride_id, ride_id))
