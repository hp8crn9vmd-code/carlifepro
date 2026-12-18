"""QA-04 independent archive and staging checks. Never print archive payloads."""
import hashlib
import io
import os
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import sys
import tempfile
from zipfile import ZipFile
import xml.etree.ElementTree as ET

ROOT = Path(sys.argv[1]).resolve()
BUILD = Path(sys.argv[2]).resolve()
STAGE = Path(sys.argv[3]).resolve()
LIFE = (ROOT / "CarLife-Phone-Lib").is_dir()
PREFIX = "carlife.phone.sdk" if LIFE else "carlinkpro.sdk"
ANDROID = "{http://schemas.android.com/apk/res/android}"

def require(ok, message):
    if not ok:
        raise AssertionError(message)

def digest(data):
    return hashlib.sha256(data).hexdigest()

def readzip(source):
    result = {}
    with ZipFile(source) as z:
        require(z.testzip() is None, "archive CRC failure")
        for info in z.infolist():
            name = info.filename
            path = PurePosixPath(name)
            require(not path.is_absolute() and ".." not in path.parts and "\\" not in name,
                    "unsafe archive path")
            require(not stat.S_ISLNK(info.external_attr >> 16), "archive symlink")
            if info.is_dir():
                continue
            require(name not in result, "duplicate archive member")
            result[name] = (z.read(info), info.external_attr >> 16)
    return result

def payload(source):
    return {name: data for name, (data, mode) in readzip(source).items()}

def check_manifest(data):
    require(data == (ROOT / "sdk/AndroidManifest.xml").read_bytes(), "manifest changed")
    m = ET.fromstring(data)
    require(m.tag == "manifest" and m.get("package") == PREFIX, "manifest package mismatch")
    require(m.find("uses-sdk").get(ANDROID + "minSdkVersion") == "29", "minSdk mismatch")

def compare_jar(raw, packaged, module):
    expected = payload(raw)
    actual = payload(io.BytesIO(packaged))
    key = "META-INF/main.kotlin_module"
    renamed = "META-INF/" + ("carlifepro_" if LIFE else "carlinkpro_") + module + ".kotlin_module"
    if key in expected:
        require(renamed in actual and key not in actual, "module path not namespaced")
        actual[key] = actual.pop(renamed)
    require(expected == actual, "JAR class/resource bytes differ: " + module)
    require(any(n.endswith(".class") for n in expected), "empty JAR")
    return set(expected)

def no_private_material(name, data):
    # Focused artifact hygiene, not a general proof that secrets cannot exist.
    patterns = [
        rb"-----BEGIN (?:RSA |EC |DSA |OPENSSH |ENCRYPTED )?PRIVATE KEY-----",
        rb"gh[pousr]_[A-Za-z0-9]{30,}",
        rb"github_pat_[A-Za-z0-9_]{40,}",
        rb"AKIA[A-Z0-9]{16}",
    ]
    require(not any(re.search(p, data) for p in patterns), "credential marker in " + name)
    require(not name.lower().endswith((".pem", ".key", ".p12", ".pfx", ".jks", ".keystore")),
            "unexpected credential container")

def check_checksums(files, checksum, expected_names):
    rows = {}
    for line in checksum.decode("utf-8").splitlines():
        if not line.strip():
            continue
        match = re.fullmatch(r"([a-f0-9]{64})  (.+)", line)
        require(match is not None, "bad checksum line")
        sha, name = match.groups()
        name = name.removeprefix("./")
        require(name not in rows, "duplicate checksum path")
        rows[name] = sha
    require(set(rows) == set(expected_names), "checksum coverage mismatch")
    for name, sha in rows.items():
        require(digest(files[name]) == sha, "checksum mismatch: " + name)

def check_build():
    if LIFE:
        full = BUILD / "sdk/build/carlifepro.aar"
        libraries = {"libs/carlifepro.jar": BUILD / "sdk/build/carlifepro.jar"}
        approved = BUILD / "sdk/build/carlifepro-adapter.aar"
    else:
        full = BUILD / "sdk/build/carlinkpro.aar"
        libraries = {"libs/carlinkpro.jar": BUILD / "build/carlinkpro.jar",
                     "libs/device.jar": BUILD / "build/device.jar"}
        approved = full
    entries = payload(full)
    require(set(entries) == {"AndroidManifest.xml", "R.txt", "classes.jar", *libraries}, "full AAR layout mismatch")
    check_manifest(entries["AndroidManifest.xml"])
    require(entries["R.txt"] == b"", "R.txt not empty")
    sdk = payload(io.BytesIO(entries["classes.jar"]))
    # Independently compiled adapter classes are produced by the shell harness.
    require(sdk == payload(BUILD / "qa04-classes.jar"), "SDK compiler payload differs")
    classes = {n for n in sdk if n.endswith(".class")}
    require(classes and all(n.startswith(PREFIX.replace(".", "/") + "/") for n in classes), "SDK namespace mismatch")
    seen = set(sdk)
    for member, raw in libraries.items():
        compare_jar(raw, entries[member], raw.stem)
        names = set(payload(io.BytesIO(entries[member])))
        require(not (seen & names - {"META-INF/MANIFEST.MF"}), "duplicate JAR members")
        seen.update(names)
    if LIFE:
        adapter = payload(approved)
        require(set(adapter) == {"AndroidManifest.xml", "R.txt", "classes.jar"}, "adapter-only boundary violation")
        require(all(adapter[n] == entries[n] for n in adapter), "adapter differs from compiler output")
        require(len(classes) == 36, "unexpected adapter class count")
    require((STAGE / approved.name).read_bytes() == approved.read_bytes(), "staged AAR differs from independent build")
    print("QA-04 archive layout, CRC, manifest, class payloads, Kotlin metadata and independent stage equality passed")
    return approved.name

def check_stage(aar_name):
    expected = {"LICENSE": ROOT / "LICENSE", "README.md": ROOT / "sdk/README.md",
                "VERIFICATION.md": ROOT / "sdk/VERIFICATION.md"}
    if LIFE:
        expected.update({"00-START-HERE.md": ROOT / "sdk/00-START-HERE.md", "NOTICE": ROOT / "sdk/NOTICE"})
        for folder in ("licenses", "reports"):
            for source in (ROOT / "sdk" / folder).rglob("*"):
                if source.is_file():
                    expected[source.relative_to(ROOT / "sdk").as_posix()] = source
    else:
        expected.update({name: ROOT / name for name in ("upstream.lock", "sources.lock", "dependencies", "dependencies.sha256")})
    files = {}
    for path in STAGE.rglob("*"):
        require(not path.is_symlink(), "staging symlink")
        if path.is_file():
            files[path.relative_to(STAGE).as_posix()] = path.read_bytes()
    require(set(files) == {*expected, aar_name, "SHA256SUMS"}, "staged file allowlist mismatch")
    for name, source in expected.items():
        require(files[name] == source.read_bytes(), "notice/provenance content mismatch: " + name)
    check_checksums(files, files["SHA256SUMS"], set(files) - {"SHA256SUMS"})
    for name, data in files.items():
        if name != aar_name:
            no_private_material(name, data)
    for name, data in payload(STAGE / aar_name).items():
        no_private_material(name, data)
        if name.endswith(".jar"):
            for inner, content in payload(io.BytesIO(data)).items():
                no_private_material(inner, content)
    print("QA-04 staging allowlist, license/provenance bytes, complete checksum coverage and credential-marker checks passed")

def git(*args, **kwargs):
    return subprocess.check_output(["git", "-C", str(ROOT), *args], **kwargs)

# Last pinned baseline whose sdk/src equals the published sdk-additions-34744ac export.
EXPORT_SOURCES = "5bd048353eaed76e95c11bb082e5a92f2ad03e36"

def check_export(directory):
    d = Path(directory)
    hashes = {
        "CarLifePro-34744ac-SHA256SUMS.txt": "c5f47143b3b6d1c98949aad9c0b41a503959be35e420a9dc56d907e7a199ad53",
        "CarLifePro-adapter-only-34744ac.aar": "6862908434307c61fb0a98b62d49a4b43802fd6bcd1f964666e3cea95b6554c5",
        "CarLifePro-SDK-additions-34744ac.patch": "a1183f54de3c3002741e92951b71b10c442b1cd1a1cd0d3e61794f81ef38062b",
        "CarLifePro-SDK-additions-34744ac.zip": "9e20cb6b3f757f9ff873f1de649788a6c3631263c5dfa6b012523ee0569362cd",
    }
    files = {name: (d / name).read_bytes() for name in hashes}
    for name, sha in hashes.items():
        require(digest(files[name]) == sha, "historical release digest mismatch")
    checksum = "CarLifePro-34744ac-SHA256SUMS.txt"
    check_checksums(files, files[checksum], set(files) - {checksum})
    members = readzip(d / "CarLifePro-SDK-additions-34744ac.zip")
    zip_files = {name: data for name, (data, mode) in members.items()}
    # CLP-IMP-03 changed sdk/src (adaptive bitrate) and CLP-IMP-05 sdk/test, so the 34744ac export is historical: its
    # sources and SDK tests must equal the last baseline before those changes, and the rebuilt adapter must equal the
    # published one only while the repository still carries those sources. Every other exported file must still equal
    # the repository.
    sources = {name for name in zip_files if name.startswith(("sdk/src/", "sdk/test/"))}
    current = all((ROOT / name).is_file() and (ROOT / name).read_bytes() == zip_files[name]
                  for name in sources if name.startswith("sdk/src/"))
    for name in sources:
        require(git("show", f"{EXPORT_SOURCES}:{name}") == zip_files[name], "export source differs from its baseline: " + name)
    if current:
        require(files["CarLifePro-adapter-only-34744ac.aar"] == (STAGE / "carlifepro-adapter.aar").read_bytes(),
                "published adapter differs from rebuilt adapter")
    else:
        print("QA-04 34744ac adapter is historical: sdk/src changed after " + EXPORT_SOURCES[:7] + " (CLP-IMP-03)")
    require("sdk/SHA256SUMS" in zip_files, "export checksum missing")
    check_checksums(zip_files, zip_files["sdk/SHA256SUMS"], set(zip_files) - {"sdk/SHA256SUMS"})
    for name, data in zip_files.items():
        require(name.startswith("sdk/") and not name.endswith((".jar", ".aar", ".apk", ".so")), "unexpected export member")
        if name not in sources:
            require((ROOT / name).is_file() and (ROOT / name).read_bytes() == data, "export file differs from repository: " + name)
        no_private_material(name, data)
    patch = d / "CarLifePro-SDK-additions-34744ac.patch"
    no_private_material(patch.name, patch.read_bytes())
    baseline = "5d4771fe8bada282811923c26fdabe65f769bbb1"
    expected = {"sdk/.gitignore", "sdk/AndroidManifest.xml", "sdk/README.md", "sdk/VERIFICATION.md",
                "sdk/build.sh", "sdk/legacy.sh", "sdk/package.py", "sdk/robolectric.lock",
                "sdk/test.sh", "sdk/tests.sha256",
                *[n for n in zip_files if n.startswith(("sdk/src/", "sdk/test/"))]}
    require(len(expected) == 19, "unexpected source export count")
    with tempfile.TemporaryDirectory() as tmp:
        env = dict(os.environ, GIT_INDEX_FILE=str(Path(tmp) / "index"))
        git("read-tree", baseline, env=env)
        original = git("write-tree", env=env)
        git("apply", "--cached", "--check", str(patch), env=env)
        git("apply", "--cached", str(patch), env=env)
        diff = git("diff", "--cached", "--name-status", "-z", baseline, env=env).decode().split("\0")
        require(not diff[-1], "bad diff record")
        changed = set()
        for mode, name in zip(diff[0:-1:2], diff[1:-1:2]):
            require(mode == "A" and name in members, "patch modifies original or adds unexpected path")
            changed.add(name)
            record = git("ls-files", "--stage", "--", name, env=env).decode().split()
            data, filemode = members[name]
            require(record[0] == ("100755" if filemode & stat.S_IXUSR else "100644"), "export mode mismatch")
            oid = git("hash-object", "--stdin", input=data).decode().strip()
            require(record[1] == oid, "patch/ZIP blob mismatch")
        require(expected <= changed, "patch missing original SDK additions")
        git("apply", "--cached", "--reverse", str(patch), env=env)
        require(git("write-tree", env=env) == original, "patch reversal changed baseline")
    print("QA-04 published ZIP/Patch/AAR digests, source equivalence, file modes and patch reversal passed")

if __name__ == "__main__":
    name = check_build()
    check_stage(name)
    if LIFE:
        require(len(sys.argv) == 5, "published export directory required")
        check_export(sys.argv[4])
    else:
        require(len(sys.argv) == 4, "unexpected export input")
        print("QA-04 ZIP/Patch: no historical export format in CarLinkPro; not applicable to existing artifact set")
    print("QA-04 artifact integrity checks passed")
