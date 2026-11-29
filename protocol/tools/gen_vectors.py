#!/usr/bin/env python3
"""Generates protocol/vectors/*.json. Reference implementation of the parts of PROTOCOL.md
that the vectors cover. Run from anywhere: python3 protocol/tools/gen_vectors.py

The test certificate is kept in vectors/fingerprint.json and reused on every run, so the
output is stable.
"""
import base64, hashlib, json, os, struct, subprocess, sys, tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "..", "vectors")
MAX_LEN = 1 + 1024 * 1024


def b64u(b):
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def frame(ftype, payload):
    return struct.pack(">IB", 1 + len(payload), ftype) + payload


def jframe(obj):
    return frame(1, json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode())


def write(name, data):
    with open(os.path.join(OUT, name), "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
        f.write("\n")


# ---------- frames ----------
def frames():
    hello = {"t": "hello", "v": 1, "name": "Mac", "platform": "macos"}
    ping = {"t": "ping", "n": 7}
    valid = [
        {"name": "hello", "hex": jframe(hello).hex(), "type": 1, "payload": json.dumps(hello, separators=(",", ":"))},
        {"name": "unicode text", "hex": jframe({"t": "clip", "text": "çğış 🙂"}).hex(), "type": 1,
         "payload": json.dumps({"t": "clip", "text": "çğış 🙂"}, ensure_ascii=False, separators=(",", ":"))},
        {"name": "empty payload, unknown type", "hex": frame(0x7F, b"").hex(), "type": 0x7F, "payload_hex": ""},
        {"name": "binary payload, unknown type", "hex": frame(0x02, bytes([0, 1, 2, 255])).hex(), "type": 2, "payload_hex": "000102ff"},
    ]
    # A stream: decoder yields JSON frames in order and skips unknown types.
    stream = jframe(ping) + frame(0x09, b"skip me") + jframe({"t": "pong", "n": 7})
    max_ok = frame(0x05, b"\x00" * (MAX_LEN - 1))
    invalid = [
        {"name": "zero length", "hex": "00000000", "error": "invalid_length"},
        {"name": "length over max", "hex": struct.pack(">IB", MAX_LEN + 1, 1).hex(), "error": "invalid_length"},
        {"name": "length 0xffffffff", "hex": "ffffffff01", "error": "invalid_length"},
        {"name": "truncated header", "hex": "000000", "error": "truncated"},
        {"name": "truncated payload", "hex": jframe(ping).hex()[:-4], "error": "truncated"},
        {"name": "invalid utf-8 in json frame", "hex": frame(1, b'{"t":"clip","text":"\xff"}').hex(), "error": "invalid_payload"},
        {"name": "json frame not an object", "hex": frame(1, b'[1,2]').hex(), "error": "invalid_payload"},
        {"name": "json frame not json", "hex": frame(1, b'hello').hex(), "error": "invalid_payload"},
        {"name": "utf-8 BOM before object", "hex": frame(1, b'\xef\xbb\xbf{"t":"ping","n":1}').hex(), "error": "invalid_payload"},
        {"name": "utf-16le payload", "hex": frame(1, '{"t":"ping","n":1}'.encode("utf-16-le")).hex(), "error": "invalid_payload"},
    ]
    write("frames.json", {
        "about": "Frame codec. 'valid': decoding 'hex' yields one frame of 'type' whose payload is 'payload' (UTF-8) or 'payload_hex'. "
                 "'stream': decoding yields the JSON payloads in 'expect' in order, skipping unknown types. "
                 "'invalid': decoding 'hex' as a complete stream fails with 'error'. "
                 "'max_length_frame': a frame of exactly the maximum length is valid; only its header is given (hex) and its type.",
        "max_length": MAX_LEN,
        "valid": valid,
        "stream": {"hex": stream.hex(), "expect": [json.dumps(ping, separators=(",", ":")), json.dumps({"t": "pong", "n": 7}, separators=(",", ":"))]},
        "max_length_frame": {"header_hex": max_ok[:5].hex(), "type": 5, "payload_length": MAX_LEN - 1},
        "invalid": invalid,
    })


# ---------- messages ----------
def messages():
    ok = []
    ign = []

    def good(name, msg, expect=None):
        raw = msg if isinstance(msg, str) else json.dumps(msg, ensure_ascii=False)
        ok.append({"name": name, "json": raw, "expect": expect if expect is not None else msg})

    def bad(name, raw):
        ign.append({"name": name, "json": raw if isinstance(raw, str) else json.dumps(raw, ensure_ascii=False)})

    good("hello", {"t": "hello", "v": 1, "name": "Pixel", "platform": "android"})
    good("hello with unknown field", {"t": "hello", "v": 1, "name": "Mac", "platform": "macos", "future": [1]},
         {"t": "hello", "v": 1, "name": "Mac", "platform": "macos"})
    good("ping", {"t": "ping", "n": 0})
    good("pong", {"t": "pong", "n": 4294967296})
    good("ping int64 max", {"t": "ping", "n": 9223372036854775807})
    good("ping int64 min", {"t": "ping", "n": -9223372036854775808})
    good("clip with valid surrogate pair escape", '{"t":"clip","text":"\\ud83d\\ude42"}', {"t": "clip", "text": "🙂"})
    good("error with msg", {"t": "error", "code": "version", "msg": "need v1"})
    good("error without msg", {"t": "error", "code": "version"})
    good("unpair", {"t": "unpair"})
    good("unpair with unknown field", {"t": "unpair", "why": "x"}, {"t": "unpair"})
    good("pair.request", {"t": "pair.request", "token": "AAECAwQFBgcICQoLDA0ODw", "name": "Pixel", "platform": "android"})
    good("pair.ok", {"t": "pair.ok", "name": "Mac"})
    good("pair.fail", {"t": "pair.fail", "reason": "token"})
    good("pair.fail null reason", {"t": "pair.fail", "reason": None}, {"t": "pair.fail"})
    good("battery", {"t": "battery", "level": 0, "charging": False})
    good("battery full", {"t": "battery", "level": 100, "charging": True})
    good("ring on", {"t": "ring", "on": True})
    good("clip unicode", {"t": "clip", "text": "Merhaba dünya\n🙂"})
    good("clip empty", {"t": "clip", "text": ""})
    good("url", {"t": "url", "url": "https://example.com/a?b=c"})
    good("notif full", {"t": "notif", "key": "0|com.whatsapp|1|null|10123", "pkg": "com.whatsapp", "app": "WhatsApp",
                        "title": "Ali", "text": "Selam", "time": 1764331200000})
    good("notif minimal", {"t": "notif", "key": "k", "pkg": "p", "app": "A", "time": 0})
    good("notif.gone", {"t": "notif.gone", "key": "k"})
    good("notif.dismiss", {"t": "notif.dismiss", "key": "k"})
    good("file.offer", {"t": "file.offer", "id": "AAECAwQFBgcICQoLDA0ODw", "name": "photo.jpg", "size": 5000000000})
    good("file.offer empty file", {"t": "file.offer", "id": "AAECAwQFBgcICQoLDA0ODw", "name": "a", "size": 0})
    good("file.result ok", {"t": "file.result", "id": "AAECAwQFBgcICQoLDA0ODw", "ok": True})
    good("file.result fail", {"t": "file.result", "id": "AAECAwQFBgcICQoLDA0ODw", "ok": False, "reason": "hash"})
    good("file.cancel", {"t": "file.cancel", "id": "AAECAwQFBgcICQoLDA0ODw"})
    good("file.open push", {"t": "file.open", "id": "AAECAwQFBgcICQoLDA0ODw", "dir": "push"})
    good("file.open pull", {"t": "file.open", "id": "AAECAwQFBgcICQoLDA0ODw", "dir": "pull"})

    bad("unknown type", {"t": "teleport", "where": "moon"})
    bad("missing t", {"v": 1})
    bad("t not a string", {"t": 1})
    bad("hello missing name", {"t": "hello", "v": 1, "platform": "macos"})
    bad("hello v as string", {"t": "hello", "v": "1", "name": "x", "platform": "macos"})
    bad("battery level over 100", {"t": "battery", "level": 101, "charging": False})
    bad("battery level negative", {"t": "battery", "level": -1, "charging": False})
    bad("battery charging as int", {"t": "battery", "level": 50, "charging": 1})
    bad("battery level fractional", '{"t":"battery","level":50.5,"charging":false}')
    bad("clip text null", {"t": "clip", "text": None})
    bad("notif missing key", {"t": "notif", "pkg": "p", "app": "A", "time": 0})
    bad("notif title wrong type", {"t": "notif", "key": "k", "pkg": "p", "app": "A", "time": 0, "title": 5})
    bad("file.offer negative size", {"t": "file.offer", "id": "x", "name": "a", "size": -1})
    bad("file.open bad dir", {"t": "file.open", "id": "x", "dir": "sideways"})
    bad("ring on as string", {"t": "ring", "on": "true"})
    bad("ping above int64", '{"t":"ping","n":9223372036854775808}')
    bad("ping far above int64", '{"t":"ping","n":18446744073709551615}')
    bad("ping exponent", '{"t":"ping","n":1e3}')
    bad("clip lone high surrogate", '{"t":"clip","text":"a\\ud800b"}')
    bad("clip lone low surrogate", '{"t":"clip","text":"\\udc00"}')
    bad("notif title lone surrogate", '{"t":"notif","key":"k","pkg":"p","app":"A","time":0,"title":"\\ud800"}')

    write("messages.json", {
        "about": "Message decoding. 'valid': parsing 'json' gives a message equal to 'expect' "
                 "(absent optional fields and null are the same). 'ignored': the receiver ignores the message.",
        "valid": ok,
        "ignored": ign,
    })


# ---------- fingerprint ----------
def fingerprint():
    path = os.path.join(OUT, "fingerprint.json")
    tmp = os.path.join(OUT, ".cert.b64.tmp")
    if os.path.exists(tmp):
        cert_b64 = open(tmp).read().replace("\n", "")
        os.remove(tmp)
    else:
        cert_b64 = json.load(open(path))["cert_der_base64"]
    der = base64.b64decode(cert_b64)
    with tempfile.NamedTemporaryFile(suffix=".der", delete=False) as f:
        f.write(der)
        name = f.name
    pub = subprocess.run(["openssl", "x509", "-inform", "DER", "-in", name, "-pubkey", "-noout"], check=True, capture_output=True).stdout
    spki = subprocess.run(["openssl", "pkey", "-pubin", "-outform", "DER"], input=pub, check=True, capture_output=True).stdout
    os.remove(name)
    k1tmp = os.path.join(OUT, ".k1.b64.tmp")
    if os.path.exists(k1tmp):
        k1 = open(k1tmp).read().strip()
        os.remove(k1tmp)
    else:
        k1 = json.load(open(path))["rejected"][0]["cert_der_base64"]
    write("fingerprint.json", {
        "about": "Fingerprint = base64url(SHA-256(SubjectPublicKeyInfo DER)), no padding. Certificates in 'rejected' "
                 "do not carry a P-256 key and must be refused. "
                 "'spki_der_base64' is given to help debugging.",
        "cert_der_base64": cert_b64,
        "spki_der_base64": base64.b64encode(spki).decode(),
        "fingerprint": b64u(hashlib.sha256(spki).digest()),
        "rejected": [{"name": "secp256k1 key", "cert_der_base64": k1}],
    })


# ---------- pairing uri ----------
def pairing():
    fp = "jxTxjXKusqXaQ8rycfG7QP6JV5TK3X2RVSRFlN8H9m8"
    tok = "AAECAwQFBgcICQoLDA0ODw"
    base = f"synq://pair?v=1&fp={fp}&t={tok}&p=47474"
    valid = [
        {"name": "full", "uri": base + "&h=192.168.1.20,fd7a:115c:a1e0::1&n=Ali%27nin%20MacBook%20%C3%A7",
         "expect": {"fp": fp, "token": tok, "port": 47474, "hosts": ["192.168.1.20", "fd7a:115c:a1e0::1"], "name": "Ali'nin MacBook ç"}},
        {"name": "no name, one host, extra param, reordered", "uri": f"synq://pair?h=mac.local&x=1&p=1&t={tok}&fp={fp}&v=1",
         "expect": {"fp": fp, "token": tok, "port": 1, "hosts": ["mac.local"], "name": None}},
    ]
    invalid = [
        {"name": "wrong scheme", "uri": base.replace("synq://", "http://") + "&h=a", "error": "invalid"},
        {"name": "wrong path", "uri": base.replace("pair", "pear") + "&h=a", "error": "invalid"},
        {"name": "missing h", "uri": base, "error": "invalid"},
        {"name": "empty h", "uri": base + "&h=", "error": "invalid"},
        {"name": "missing fp", "uri": f"synq://pair?v=1&t={tok}&p=47474&h=a", "error": "invalid"},
        {"name": "fp wrong length", "uri": f"synq://pair?v=1&fp={fp[:-1]}&t={tok}&p=47474&h=a", "error": "invalid"},
        {"name": "fp not base64url", "uri": f"synq://pair?v=1&fp={fp[:-1]}+&t={tok}&p=47474&h=a", "error": "invalid"},
        {"name": "token wrong length", "uri": f"synq://pair?v=1&fp={fp}&t=AAEC&p=47474&h=a", "error": "invalid"},
        {"name": "port zero", "uri": f"synq://pair?v=1&fp={fp}&t={tok}&p=0&h=a", "error": "invalid"},
        {"name": "port too big", "uri": f"synq://pair?v=1&fp={fp}&t={tok}&p=65536&h=a", "error": "invalid"},
        {"name": "port not a number", "uri": f"synq://pair?v=1&fp={fp}&t={tok}&p=80a&h=a", "error": "invalid"},
        {"name": "missing v", "uri": f"synq://pair?fp={fp}&t={tok}&p=47474&h=a", "error": "invalid"},
        {"name": "v 2", "uri": f"synq://pair?v=2&fp={fp}&t={tok}&p=47474&h=a", "error": "unsupported"},
    ]
    write("pairing_uri.json", {
        "about": "Pairing URI parsing. 'name' null means absent. fp must be 43 base64url chars, token 22.",
        "valid": valid,
        "invalid": invalid,
    })


# ---------- file names ----------
def sanitize(name):
    import re
    name = re.split(r"[/\\]", name)[-1]
    bidi = {0x200E, 0x200F, 0x202A, 0x202B, 0x202C, 0x202D, 0x202E, 0x2066, 0x2067, 0x2068, 0x2069}
    name = "".join(c for c in name if not (ord(c) < 0x20 or 0x7F <= ord(c) <= 0x9F or ord(c) in bidi))
    name = name.replace(":", "_")
    name = name.rstrip(" .")
    name = name.lstrip(" ")
    n = len(name) - len(name.lstrip("."))
    name = "_" * n + name[n:]
    if not name:
        name = "file"
    if len(name.encode()) > 255:
        i = name.rfind(".")
        if i > 0 and len(name[i:].encode()) <= 32:
            stem, ext = name[:i], name[i:]
        else:
            stem, ext = name, ""
        while len((stem + ext).encode()) > 255:
            stem = stem[:-1]
        name = (stem + ext).rstrip(" .")
    return name


def filenames():
    cases = [
        "photo.jpg", "../../etc/passwd", "..\\..\\Windows\\win.ini", "/abs/path/report.pdf",
        "a/b/", "..", ".", "...", "", "   ", ".bashrc", "..hidden.txt", " .x ",
        "tab\tname\n.txt", "nul\u0000byte", "del\u007fchar", "C:evil.txt", "trailing dots...", "trailing space ",
        "Türkçe çğış.txt", "emoji 🙂.png", "a" * 300 + ".txt", "ç" * 200 + ".jpeg",
        "🙂" * 70, "invoice\u202egpj.exe", "c1\u0085\u009fchars", "rtl\u200f\u2066mark\u2069",
        "a" * 254 + " b", "a" * 253 + ". b", "x." + "y" * 300, "s" * 300 + "." + "e" * 31, "s" * 300 + "." + "e" * 32,
    ]
    write("filenames.json", {
        "about": "File name sanitizing, PROTOCOL.md section 9. 'in' -> 'out'.",
        "cases": [{"in": c, "out": sanitize(c)} for c in cases],
    })


# ---------- file stream ----------
def filestream():
    data = bytes(range(256)) * 4 + b"synq"
    fid = "AAECAwQFBgcICQoLDA0ODw"
    write("filestream.json", {
        "about": "Data connection, PROTOCOL.md section 8: one file.open frame, then exactly 'size' bytes, then their SHA-256 (32 bytes). "
                 "'stream_hex' is what the sender writes for a push. A receiver given 'tampered_hex' must reject it (hash mismatch).",
        "id": fid,
        "size": len(data),
        "data_hex": data.hex(),
        "sha256_hex": hashlib.sha256(data).hexdigest(),
        "stream_hex": (jframe({"t": "file.open", "id": fid, "dir": "push"}) + data + hashlib.sha256(data).digest()).hex(),
        "tampered_hex": (jframe({"t": "file.open", "id": fid, "dir": "push"}) + data[:-1] + b"X" + hashlib.sha256(data).digest()).hex(),
    })


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    frames(); messages(); fingerprint(); pairing(); filenames(); filestream()
    print("vectors written to", os.path.normpath(OUT))
