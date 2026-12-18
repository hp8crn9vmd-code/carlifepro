"""Check the reference tree, index and raw files before building in isolation."""
import hashlib
import os
from pathlib import Path
import stat
import subprocess
import sys


def git(*args):
    return subprocess.check_output(["git", *args])


def tree(ref):
    entries = {}
    for record in git("ls-tree", "-rz", ref).split(b"\0"):
        if record:
            meta, path = record.split(b"\t", 1)
            entries[os.fsdecode(path)] = meta
    return entries


base = sys.argv[1]
subprocess.run(["git", "merge-base", "--is-ancestor", base, "HEAD"], check=True)
LAYOUT = ("docs/", "tools/", "tests/", "release/")
WRAPPER = {"project", ".github/workflows/sdk.yml"}


def wrapper(name):
    return name in WRAPPER or name.startswith(LAYOUT)


# The baseline commit also carries the verification layout; only the library sources are pinned.
old = {name: entry for name, entry in tree(base).items() if not wrapper(name)}
tip = tree("HEAD")
staged = {}
for record in git("ls-files", "--stage", "-z").split(b"\0"):
    if record:
        info, path = record.split(b"\t", 1)
        mode, oid, stage = info.split()
        if stage != b"0":
            sys.exit("Resolve the index conflict before verification")
        staged[os.fsdecode(path)] = mode + b" blob " + oid
local = set(os.fsdecode(p) for p in git("ls-files", "-z", "--others", "--exclude-standard").split(b"\0") if p)
# Untracked build output elsewhere cannot enter the isolated git archive.
inputs = {p for p in local if p.startswith(("sdk/", "CarLife-Phone-Lib/", "engine/", "integration/", "android/", "device/"))}
extra = (tip.keys() | staged.keys() | inputs) - old.keys()
for name in sorted(extra):
    if not wrapper(name):
        sys.exit(f"Unexpected path outside the layout: {name}")

# The baseline includes CLP-QA06-01 and the CLP-IMP-01 to 05 engine and SDK changes (docs/CLP-IMP-0*.md); no other delta is allowed.
manifest = []
for name, entry in old.items():
    if tip.get(name) != entry or staged.get(name) != entry:
        sys.exit(f"Changed original in commit or index: {name}")
    path = Path(name)
    if not path.is_file() or path.is_symlink() or path.resolve() != Path.cwd() / path:
        sys.exit(f"Missing or redirected original: {name}")
    data = path.read_bytes()
    mode = b"100755" if path.stat().st_mode & stat.S_IXUSR else b"100644"
    oid = hashlib.sha1(b"blob %d\0" % len(data) + data).hexdigest().encode()
    if entry != mode + b" blob " + oid:
        sys.exit(f"Original bytes or mode changed: {name}")
    manifest.append(f"{hashlib.sha256(data).hexdigest()}  {name}")
if "--hashes" in sys.argv:
    print("\n".join(manifest))
else:
    print(f"Verified {len(old)} unchanged original files at {base}")
