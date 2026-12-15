"""The sealed objects in the bucket, version 1. The byte layout is in README.md; the app's side is `DropWire` (Drop.kt).

Karoo to server: `open_chunk` opens a piece of a ride log. `seal` makes one, as the app does; only tests use it.
Server to Karoo: `seal_out` encrypts to the Karoo's key and signs. `open_out` opens it, as the app does; only for tests.

Standard library plus the openssl program, which is always run with an argument list and never through a shell.
"""
import hashlib
import hmac
import os
import shutil
import struct
import subprocess
import tempfile
import zlib

VERSION = 1
MAGIC = b"KDRP"
MAX_NAME = 64
MAX_PLAIN = 2 << 20          # the app cuts chunks at 1 MiB; twice that is refused
MAC_LEN = 32
OUT_MAGIC = b"KDRO"
MAX_OUT_PLAIN = 8 << 20      # the app refuses more

OPENSSL = shutil.which("openssl") or "/usr/bin/openssl"
OAEP = ["-pkeyopt", "rsa_padding_mode:oaep", "-pkeyopt", "rsa_oaep_md:sha256", "-pkeyopt", "rsa_mgf1_md:sha256"]
# The Karoo's private key lives in the Android Keystore, which on Android 12 does OAEP with SHA-256 only together with
# MGF1-SHA-1. So keys wrapped for the Karoo use that pair.
OAEP_TO_DEVICE = ["-pkeyopt", "rsa_padding_mode:oaep", "-pkeyopt", "rsa_oaep_md:sha256", "-pkeyopt", "rsa_mgf1_md:sha1"]
PSS = ["-pkeyopt", "digest:sha256", "-pkeyopt", "rsa_padding_mode:pss", "-pkeyopt", "rsa_pss_saltlen:32",
       "-pkeyopt", "rsa_mgf1_md:sha256"]


class BadObject(Exception):
    """These bytes are not an object we accept. `reason` is one of a few fixed words."""

    def __init__(self, reason):
        super().__init__(reason)
        self.reason = reason


def openssl(args, data=b""):
    """Runs openssl with data on stdin; what it prints, or None when it fails."""
    r = subprocess.run([OPENSSL] + args, input=data, capture_output=True, timeout=60)
    return r.stdout if r.returncode == 0 else None


# `openssl enc` takes a raw key only as an argument, where other users of this computer can see it while it runs. Such a
# key opens one object and nothing else.
def encrypt(key, iv, data):
    return openssl(["enc", "-aes-256-cbc", "-K", key.hex(), "-iv", iv.hex()], data)


def decrypt(key, iv, data):
    return openssl(["enc", "-d", "-aes-256-cbc", "-K", key.hex(), "-iv", iv.hex()], data)


def mac(key, data):
    return hmac.new(key, data, hashlib.sha256).digest()


def inflate(packed, length):
    """The content, which must be exactly `length` bytes. Never unpacks more than that: a small object can claim to be huge."""
    try:
        z = zlib.decompressobj()
        plain = z.decompress(packed, length + 1)
    except zlib.error:
        raise BadObject("bad_compression") from None
    if not z.eof or z.unused_data or len(plain) != length:
        raise BadObject("bad_length")
    return plain


# ---- Karoo to server ----

def parse(blob):
    """(name, start, end, wrapped keys, iv, ciphertext, mac, the bytes the mac covers). Checks the structure only."""
    try:
        if blob[:4] != MAGIC:
            raise BadObject("not_a_chunk")
        if blob[4] != VERSION:
            raise BadObject("unknown_version")
        n = blob[5]
        if not 1 <= n <= MAX_NAME:
            raise BadObject("bad_header")
        name = blob[6:6 + n].decode("ascii")
        at = 6 + n
        start, end, w = struct.unpack(">QQH", blob[at:at + 18])
        at += 18
        wrapped, iv, body, tag = blob[at:at + w], blob[at + w:at + w + 16], blob[at + w + 16:-MAC_LEN], blob[-MAC_LEN:]
    except (IndexError, struct.error, UnicodeDecodeError):
        raise BadObject("bad_header") from None
    if len(wrapped) != w or len(iv) != 16 or len(body) < 16 or len(body) % 16 or not start < end:
        raise BadObject("bad_header")
    return name, start, end, wrapped, iv, body, tag, blob[:-MAC_LEN]


def open_chunk(blob, server_private):
    """(name, start, end, content) of a chunk, or BadObject. `server_private` is the path of our private key. The MAC is
    checked before anything is decrypted with AES or unpacked."""
    name, start, end, wrapped, iv, body, tag, covered = parse(blob)
    if end - start > MAX_PLAIN:
        raise BadObject("too_big")
    keys = openssl(["pkeyutl", "-decrypt", "-inkey", server_private] + OAEP, wrapped)
    if keys is None or len(keys) != 64:
        raise BadObject("bad_key")
    if not hmac.compare_digest(mac(keys[32:], covered), tag):
        raise BadObject("bad_mac")
    packed = decrypt(keys[:32], iv, body)
    if packed is None:
        raise BadObject("bad_padding")
    return name, start, end, inflate(packed, end - start)


def seal(name, start, plain, server_public, end=None):
    """A chunk with `plain` as the bytes from `start` of the log `name`. For tests; `end` lets them make one that lies."""
    keys, iv = os.urandom(64), os.urandom(16)
    wrapped = openssl(["pkeyutl", "-encrypt", "-pubin", "-inkey", server_public] + OAEP, keys)
    n = name.encode("ascii")
    covered = (MAGIC + bytes([VERSION, len(n)]) + n + struct.pack(">QQH", start, start + len(plain) if end is None else end, len(wrapped))
               + wrapped + iv + encrypt(keys[:32], iv, zlib.compress(plain)))
    return covered + mac(keys[32:], covered)


# ---- server to Karoo ----

def seal_out(name, plain, device_public, server_private):
    """`plain` under the role `name` ("manifest", "routes.json", ...), encrypted to the Karoo's key and signed with ours."""
    if len(plain) > MAX_OUT_PLAIN:
        raise ValueError("object too big")
    keys, iv = os.urandom(64), os.urandom(16)
    wrapped = openssl(["pkeyutl", "-encrypt", "-pubin", "-inkey", device_public] + OAEP_TO_DEVICE, keys)
    body = encrypt(keys[:32], iv, zlib.compress(plain, 9))
    if wrapped is None or body is None:
        raise ValueError("openssl could not seal (is the Karoo's public key there?)")
    n = name.encode("ascii")
    covered = (OUT_MAGIC + bytes([VERSION, len(n)]) + n + struct.pack(">QH", len(plain), len(wrapped)) + wrapped + iv
               + struct.pack(">I", len(body)) + body)
    covered += mac(keys[32:], covered)
    signature = openssl(["pkeyutl", "-sign", "-inkey", server_private] + PSS, hashlib.sha256(covered).digest())
    if signature is None:
        raise ValueError("openssl could not sign")
    return covered + struct.pack(">H", len(signature)) + signature


def open_out(blob, device_private, server_public):
    """(name, content), checked in the app's order: signature, MAC, then decrypt, unpack and compare the length."""
    try:
        if blob[:4] != OUT_MAGIC or blob[4] != VERSION:
            raise BadObject("not_an_object")
        n = blob[5]
        name = blob[6:6 + n].decode("ascii")
        at = 6 + n
        length, w = struct.unpack(">QH", blob[at:at + 10])
        at += 10
        wrapped, iv = blob[at:at + w], blob[at + w:at + w + 16]
        at += w + 16
        (c,) = struct.unpack(">I", blob[at:at + 4])
        body, tag = blob[at + 4:at + 4 + c], blob[at + 4 + c:at + 4 + c + MAC_LEN]
        at += 4 + c + MAC_LEN
        (s,) = struct.unpack(">H", blob[at:at + 2])
        signature = blob[at + 2:]
    except (IndexError, struct.error, UnicodeDecodeError):
        raise BadObject("bad_header") from None
    if len(signature) != s or len(body) != c or not c or c % 16 or length > MAX_OUT_PLAIN:
        raise BadObject("bad_header")
    with tempfile.NamedTemporaryFile() as f:
        f.write(signature)
        f.flush()
        if openssl(["pkeyutl", "-verify", "-pubin", "-inkey", server_public, "-sigfile", f.name] + PSS, hashlib.sha256(blob[:at]).digest()) is None:
            raise BadObject("bad_signature")
    keys = openssl(["pkeyutl", "-decrypt", "-inkey", device_private] + OAEP_TO_DEVICE, wrapped)
    if keys is None or len(keys) != 64:
        raise BadObject("bad_key")
    if not hmac.compare_digest(mac(keys[32:], blob[:at - MAC_LEN]), tag):
        raise BadObject("bad_mac")
    packed = decrypt(keys[:32], iv, body)
    if packed is None:
        raise BadObject("bad_padding")
    return name, inflate(packed, length)
