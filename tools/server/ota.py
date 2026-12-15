"""A build of the app for the Karoo to take over the air. The app's side, with the rules for when it installs, is Ota.kt.

The APK travels like a route: as `app.apk` and `app.json` in the signed manifest, so nobody else can offer one. Android
checks besides that it is signed with the same key as the app that is installed.
"""
import hashlib
import json
import os
import re
import shutil
import subprocess

from publish import compact, write_json

PACKAGE = "dev.karooride"
MAX_APK = 8 << 20                            # what the app accepts, see wire.MAX_OUT_PLAIN


class Refused(Exception):
    pass


def build_tools(given=None):
    """The folder with aapt2 and apksigner: the newest one in Android's SDK."""
    if given:
        return os.path.expanduser(given)
    for sdk in (os.environ.get("ANDROID_HOME"), "~/Android/Sdk", "~/Android/sdk", "~/Library/Android/sdk"):
        folder = os.path.join(os.path.expanduser(sdk or "/none"), "build-tools")
        if os.path.isdir(folder):
            versions = [v for v in os.listdir(folder) if re.fullmatch(r"\d+(\.\d+)*", v)]
            if versions:
                return os.path.join(folder, max(versions, key=lambda v: [int(x) for x in v.split(".")]))
    raise Refused("Android's build-tools were not found; set build_tools in the configuration")


def apk_facts(apk, tools):
    """(package, version code, sha256 of the signing certificate) as Android's tools read them from the file."""
    r = subprocess.run([os.path.join(tools, "aapt2"), "dump", "badging", apk], capture_output=True, text=True)
    m = re.search(r"^package: name='([^']+)' versionCode='(\d+)'", r.stdout, re.M)
    if not m:
        raise Refused("this is not an APK")
    r = subprocess.run([os.path.join(tools, "apksigner"), "verify", "--print-certs", apk], capture_output=True, text=True)
    certs = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})", r.stdout, re.M)
    if r.returncode != 0 or len(certs) != 1:
        raise Refused("its signature could not be checked (apksigner needs Java)")
    return m[1], int(m[2]), certs[0]


def load(folder):
    try:
        with open(os.path.join(folder, "offer.json"), encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def offer(apk, commit, folder, facts):
    """Makes `apk` the build on offer. `facts` is what apk_facts returned."""
    package, version, certificate = facts
    before = load(folder)
    if package != PACKAGE:
        raise Refused("it is %s and not %s" % (package, PACKAGE))
    if not re.fullmatch(r"[0-9a-f]{7,40}", commit or ""):
        raise Refused("it has no commit id")
    if before.get("certificate", certificate) != certificate:
        raise Refused("it is signed with another key than the builds before it; Android would not install it")
    if version <= before.get("version_code", 0):
        raise Refused("its version code %d is not above %d, which was offered before; commit first" % (version, before["version_code"]))
    if not 1 <= os.path.getsize(apk) <= MAX_APK:
        raise Refused("it is larger than the %d MB the app accepts" % (MAX_APK >> 20))
    os.makedirs(folder, exist_ok=True)
    shutil.copyfile(apk, os.path.join(folder, "app.apk.part"))
    os.replace(os.path.join(folder, "app.apk.part"), os.path.join(folder, "app.apk"))
    with open(os.path.join(folder, "app.apk"), "rb") as f:
        data = f.read()
    entry = {"version_code": version, "commit": commit, "sha256": hashlib.sha256(data).hexdigest(), "size": len(data),
             "certificate": certificate, "on_offer": True}
    write_json(os.path.join(folder, "offer.json"), entry)
    return entry


def withdraw(folder):
    """Nothing is on offer any more. The version code and the certificate stay known. False: nothing was."""
    entry = load(folder)
    if not entry.get("on_offer"):
        return False
    write_json(os.path.join(folder, "offer.json"), dict(entry, on_offer=False))
    return True


def content(folder):
    """{role: bytes} for the build on offer; empty when there is none, or its file is not the one that was offered."""
    entry = load(folder)
    if not entry.get("on_offer"):
        return {}
    try:
        with open(os.path.join(folder, "app.apk"), "rb") as f:
            data = f.read()
    except OSError:
        return {}
    if hashlib.sha256(data).hexdigest() != entry["sha256"]:
        return {}
    return {"app.apk": data, "app.json": compact({k: entry[k] for k in ("version_code", "commit", "sha256", "size")})}
