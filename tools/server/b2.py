"""The few calls of Backblaze's B2 native API that are needed. Standard library only.

Nothing here prints or stores a key or a token; errors carry the HTTP status and B2's error code only.
"""
import base64
import hashlib
import json
import urllib.error
import urllib.parse
import urllib.request

AUTHORIZE_URL = "https://api.backblazeb2.com/b2api/v2/b2_authorize_account"
TIMEOUT_S = 30


class B2Error(Exception):
    """A call failed. `status` is the HTTP status (0: no answer), `code` B2's error code or a fixed word."""

    def __init__(self, status, code):
        super().__init__("b2 %s %s" % (status, code))
        self.status, self.code = status, code


def _call(url, headers, body=None, limit=16 << 20):
    """One request. Returns the answer, at most `limit` bytes (more is an error)."""
    request = urllib.request.Request(url, data=body, headers=headers, method="GET" if body is None else "POST")
    try:
        with urllib.request.urlopen(request, timeout=TIMEOUT_S) as r:
            data = r.read(limit + 1)
    except urllib.error.HTTPError as e:
        try:
            code = str(json.loads(e.read(65536)).get("code", ""))[:40]
        except (ValueError, AttributeError, OSError):
            code = ""
        raise B2Error(e.code, "".join(c for c in code if c.isalnum() or c == "_") or "http_error") from None
    except (OSError, ValueError):
        raise B2Error(0, "network") from None
    if len(data) > limit:
        raise B2Error(0, "answer_too_big")
    return data


class Bucket:
    """One bucket, as seen by an application key that is restricted to it."""

    def __init__(self, key_id, application_key, bucket_name, authorize_url=AUTHORIZE_URL):
        basic = base64.b64encode(("%s:%s" % (key_id, application_key)).encode()).decode()
        a = json.loads(_call(authorize_url, {"Authorization": "Basic " + basic}))
        allowed = a.get("allowed", {})
        if allowed.get("bucketName") != bucket_name or not allowed.get("bucketId"):
            raise B2Error(0, "key_not_for_this_bucket")
        self._token, self._api, self._download = a["authorizationToken"], a["apiUrl"], a["downloadUrl"]
        self._bucket_id = allowed["bucketId"]
        self._upload = None

    def _api_call(self, name, **params):
        return json.loads(_call("%s/b2api/v2/%s" % (self._api, name), {"Authorization": self._token}, json.dumps(params).encode()))

    def list(self, prefix, limit):
        """Every stored version under prefix, at most `limit`: dicts with name, id, size, uploaded_ms, hide.

        A "hide" marker is a version of its own. While it is the newest one of a name, a download by name finds nothing.
        Anyone with the Karoo's key can set one, so the caller has to see them; delete() removes one like any version."""
        out, after = [], {}
        while len(out) < limit:
            page = self._api_call("b2_list_file_versions", bucketId=self._bucket_id, prefix=prefix, maxFileCount=1000, **after)
            for f in page.get("files", []):
                if f.get("action") in ("upload", "hide"):          # not "start": an unfinished upload
                    out.append({"name": str(f["fileName"]), "id": str(f["fileId"]), "size": int(f.get("contentLength") or 0),
                                "uploaded_ms": int(f.get("uploadTimestamp") or 0), "hide": f["action"] == "hide"})
            if page.get("nextFileName") is None:
                break
            after = {"startFileName": page["nextFileName"], "startFileId": page.get("nextFileId")}
        return out[:limit]

    def download(self, file_id, limit):
        return _call("%s/b2api/v2/b2_download_file_by_id?fileId=%s" % (self._download, urllib.parse.quote(file_id, safe="")),
                     {"Authorization": self._token}, limit=limit)

    def delete(self, name, file_id):
        self._api_call("b2_delete_file_version", fileName=name, fileId=file_id)

    def upload(self, name, data):
        """Stores one object and returns its file id."""
        for attempt in (0, 1):
            try:
                if self._upload is None:
                    self._upload = self._api_call("b2_get_upload_url", bucketId=self._bucket_id)
                answer = _call(self._upload["uploadUrl"], {
                    "Authorization": self._upload["authorizationToken"], "X-Bz-File-Name": urllib.parse.quote(name),
                    "Content-Type": "application/octet-stream", "X-Bz-Content-Sha1": hashlib.sha1(data).hexdigest()}, data)
                return str(json.loads(answer)["fileId"])
            except B2Error:
                self._upload = None                      # B2: after a failed upload ask for a new upload address
                if attempt:
                    raise
