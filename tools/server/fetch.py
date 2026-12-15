"""From the bucket to the logs folder: takes the pieces of ride logs the Karoo has sent.

For every `in/<log>/<start>-<end>` object, in order: download, check, decrypt, append to `<logs>/<log>`, and only then
delete the object. A log here is only ever added to, never shortened or replaced.

Whoever holds the Karoo's key can write any object into the bucket. So everything from there is checked, and an object
that does not fit stays where it is and is reported as a problem.
"""
import os
import re
import stat

import b2
import wire

OBJECT_RE = re.compile(r"^in/(ride-\d{8}-\d{6}\.log)/(\d{12})-(\d{12})\Z")
MAX_LIST = 5000                              # objects looked at in one pass
MAX_OBJECT = wire.MAX_PLAIN + 8192           # compressed text and the header are never larger than this
MAX_LOG = 64 << 20                           # a ride of ten hours is some 20 MB
MAX_LOGS, MAX_ALL = 10_000, 20 << 30         # a thief with the Karoo's key must not be able to fill the disk


def size_of(path):
    """Bytes in the file, or None when there is none. ValueError for anything that is not a plain file."""
    try:
        st = os.lstat(path)
    except FileNotFoundError:
        return None
    if not stat.S_ISREG(st.st_mode):
        raise ValueError("not a plain file")
    return st.st_size


def append(path, data):
    """Adds data to the file and waits until it is on the disk: the object in the bucket is deleted next."""
    with open(path, "ab") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())


def fetch(bucket, logs, server_private):
    """One pass. Returns {"objects", "appended" (bytes), "logs" (names that grew), "problems" ({word: [what]})}."""
    os.makedirs(logs, exist_ok=True)
    result = {"objects": 0, "appended": 0, "logs": [], "problems": {}}

    def problem(word, what):
        result["problems"].setdefault(word, []).append(what)

    def delete(o):
        try:
            bucket.delete(o["name"], o["id"])
        except b2.B2Error:
            problem("delete_failed", o["name"])          # harmless: next time it is a duplicate and goes then

    pieces = {}
    listed = bucket.list("in/", MAX_LIST)
    if len(listed) == MAX_LIST:
        problem("too_many_objects", "only the first %d were looked at" % MAX_LIST)
    for o in listed:
        if o["hide"]:
            delete(o)
            continue
        result["objects"] += 1
        m = OBJECT_RE.match(o["name"])
        if m:
            pieces.setdefault(m[1], []).append((int(m[2]), int(m[3]), o))
        else:
            problem("unexpected_object", o["name"][:100])

    here = [e.stat(follow_symlinks=False).st_size for e in os.scandir(logs)]
    count, total = len(here), sum(here)

    def take(log, start, end, o, held):
        """Handles one piece of a log of which we have `held` bytes. Returns how many we have afterwards."""
        path = os.path.join(logs, log)
        if not start < end <= MAX_LOG or end - start > wire.MAX_PLAIN or o["size"] > MAX_OBJECT:
            raise wire.BadObject("too_big")
        try:
            name, s, e, plain = wire.open_chunk(bucket.download(o["id"], MAX_OBJECT), server_private)
        except b2.B2Error as refused:
            if refused.status not in (400, 404, 416):    # these are about this one object; anything else ends the pass
                raise
            raise wire.BadObject("bad_object") from None
        if (name, s, e) != (log, start, end):
            raise wire.BadObject("header_mismatch")
        # The Karoo sends a piece again when it did not hear that it had arrived, perhaps cut differently. What we have
        # already must be the same bytes; only what lies beyond is new.
        known = max(0, min(held - start, len(plain)))
        if known:
            with open(path, "rb") as f:
                f.seek(start)
                if f.read(known) != plain[:known]:
                    raise wire.BadObject("different_content")
        if end > held:
            append(path, plain[known:])
            result["appended"] += end - held
            if log not in result["logs"]:
                result["logs"].append(log)
        delete(o)
        return max(held, end)

    for log in sorted(pieces):
        try:
            held = size_of(os.path.join(logs, log))
        except ValueError:
            problem("not_a_plain_file", log)
            continue
        if held is None:
            held, count = 0, count + 1
        for start, end, o in sorted(pieces[log], key=lambda p: (p[0], p[1], p[2]["uploaded_ms"])):
            if start > held:
                problem("gap", log)
                break
            if count > MAX_LOGS or total + max(0, end - held) > MAX_ALL:
                problem("folder_full", log)
                break
            try:
                after = take(log, start, end, o, held)
            except wire.BadObject as bad:
                problem(bad.reason, log)
                continue
            total, held = total + after - held, after
    return result
