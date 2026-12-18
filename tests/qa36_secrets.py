"""QA-36 secret scan with redacted evidence.

Usage: qa36_secrets.py ACKNOWLEDGED_FILE PATH...
Scans the given files (tracked sources, and class files or archives of built artifacts) for credential-like values.
Never prints a value: each finding is reported as location, kind, length and the first 12 hex digits of its SHA-256.
Every finding must be listed (by that fingerprint) in ACKNOWLEDGED_FILE with a reason; a listed fingerprint that is no
longer found also fails, so the list stays exact.
"""
import hashlib
import math
import re
import sys
import zipfile
from collections import Counter

PATTERNS = [
    ("private key", re.compile(rb"-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]{0,4000}?-----END [A-Z ]*PRIVATE KEY-----")),
    ("aws access key", re.compile(rb"\bAKIA[0-9A-Z]{16}\b")),
    ("github token", re.compile(rb"\bgh[pousr]_[A-Za-z0-9]{36,}\b")),
    ("google api key", re.compile(rb"\bAIza[0-9A-Za-z_\-]{35}\b")),
    ("slack token", re.compile(rb"\bxox[abposr]-[0-9A-Za-z\-]{10,}\b")),
    ("named secret", re.compile(
        rb"(?i)(?:secret|token|passw(?:or)?d|api_?key|app_?key|access_?key|private_?key|client_?secret)\w*\"?\s*[:=]\s*\"([^\"\s]{8,})\"")),
]
LITERAL = re.compile(rb"[\"']([A-Za-z0-9+/=_\-]{24,})[\"']")
CONSTANT = re.compile(rb"[A-Za-z0-9+/=_\-]{24,}")


def entropy(b):
    c = Counter(b)
    return -sum(n / len(b) * math.log2(n / len(b)) for n in c.values())


def suspicious(v):
    # Long literals that look random: mixed character classes and high entropy. Skips words, paths and hex digests
    # of the project's own pins (64 hex = SHA-256, 40 hex = git object ids), which are not secrets.
    if re.fullmatch(rb"[0-9a-f]{40}|[0-9a-f]{64}", v):
        return False
    # JVM internal names in class files (java/util/Foo, carlife/phone/x/Bar$Baz), not values.
    if re.fullmatch(rb"[A-Za-z_$][\w$]*(/[\w$]+)+/?", v):
        return False
    # A character table such as A..Z a..z 0..9: every character once, almost all in sequence.
    if len(set(v)) == len(v) and sum(b - a == 1 for a, b in zip(v, v[1:])) >= 0.9 * (len(v) - 1) - 4:
        return False
    classes = sum(bool(re.search(p, v)) for p in (rb"[a-z]", rb"[A-Z]", rb"[0-9]"))
    return classes >= 3 and entropy(v) >= 4.2


def utf8_constants(data):
    """CONSTANT_Utf8 entries of a class file (string literals, names, descriptors)."""
    if data[:4] != b"\xca\xfe\xba\xbe":
        return [data]
    count = int.from_bytes(data[8:10], "big")
    pos, i, out = 10, 1, []
    sizes = {3: 4, 4: 4, 5: 8, 6: 8, 7: 2, 8: 2, 9: 4, 10: 4, 11: 4, 12: 4, 15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2}
    while i < count:
        tag = data[pos]
        if tag == 1:
            n = int.from_bytes(data[pos + 1:pos + 3], "big")
            out.append(data[pos + 3:pos + 3 + n])
            pos += 3 + n
        else:
            pos += 1 + sizes[tag]
        i += 2 if tag in (5, 6) else 1
    return out


def scan(name, data, out, binary):
    if binary and data[:4] == b"\xca\xfe\xba\xbe":
        for c in utf8_constants(data):
            scan_text(name, c, out)
        return
    scan_text(name, data, out, binary)


def scan_text(name, data, out, binary=False):
    def add(kind, start, value):
        line = data.count(b"\n", 0, start) + 1 if not binary and not name.endswith(".class") else 0
        out.append((name, line, kind, len(value), hashlib.sha256(value).hexdigest()[:12]))
    for kind, rx in PATTERNS:
        for m in rx.finditer(data):
            add(kind, m.start(), m.group(1) if m.groups() else m.group(0))
    rx = CONSTANT if binary or name.endswith(".class") else LITERAL
    for m in rx.finditer(data):
        v = m.group(1) if m.groups() else m.group(0)
        if suspicious(v):
            add("high-entropy literal", m.start(), v)


def walk(path, out):
    if zipfile.is_zipfile(path) and path.endswith((".jar", ".aar", ".zip")):
        with zipfile.ZipFile(path) as z:
            for n in z.namelist():
                data = z.read(n)
                if n.endswith((".jar", ".zip")):
                    tmp = f"{path}!{n}"
                    import io
                    with zipfile.ZipFile(io.BytesIO(data)) as inner:
                        for m in inner.namelist():
                            scan(f"{tmp}!{m}", inner.read(m), out, True)
                else:
                    scan(f"{path}!{n}", data, out, n.endswith(".class"))
    else:
        with open(path, "rb") as f:
            data = f.read()
        scan(path, data, out, b"\0" in data[:4096])


ack_file, *paths = sys.argv[1:]
ack = {}
for line in open(ack_file):
    line = line.strip()
    if line and not line.startswith("#"):
        fp, reason = line.split(None, 1)
        ack[fp] = reason
findings = []
for p in paths:
    walk(p, findings)
unique = {}
for f in findings:
    unique.setdefault(f[4], []).append(f)
bad = [fp for fp in unique if fp not in ack]
stale = [fp for fp in ack if fp not in unique]
print(f"QA-36 secret scan: {len(paths)} files, {len(findings)} findings, {len(unique)} distinct values "
      f"({len(unique) - len(bad)} acknowledged)")
for fp, fs in sorted(unique.items()):
    where = sorted({f"{n}:{l}" if l else n for n, l, *_ in fs})
    kind, length = fs[0][2], fs[0][3]
    status = ack.get(fp, "NOT ACKNOWLEDGED")
    print(f"  {fp} {kind}, {length} chars, {len(fs)}x: {', '.join(where[:3])}{' ...' if len(where) > 3 else ''} — {status}")
if bad or stale:
    sys.exit(f"QA-36 FAIL: unacknowledged {bad}, stale acknowledgements {stale}")
