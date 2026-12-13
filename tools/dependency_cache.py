"""Prefetch only the existing hash-locked SDK dependencies for CI."""
import argparse
import hashlib
from pathlib import Path
import subprocess
import tempfile
import zipfile

MAVEN = "https://repo.maven.apache.org/maven2/"
GOOGLE = "https://dl.google.com/dl/android/maven2/"
PLATFORM = "https://dl.google.com/android/repository/platform-35_r02.zip"
PLATFORM_SHA = "0988cacad01b38a18a47bac14a0695f246bc76c1b06c0eeb8eb0dc825ab0c8e0"
API_SHA = "4566663c3876e022b4fa4ced8c8697c4ab1688267f090114fd92d027b32e619b"

def verify(path, expected):
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Not a regular dependency: {path}")
    with path.open("rb") as stream:
        actual = hashlib.file_digest(stream, "sha256").hexdigest()
    if actual != expected:
        raise ValueError(f"Dependency SHA-256 mismatch: {path}")

def fetch(url, path, expected, offline=False):
    if path.exists() or path.is_symlink():
        verify(path, expected)
        return
    if offline:
        raise ValueError(f"Offline dependency missing: {path}")
    if not url.startswith((MAVEN, GOOGLE, "https://dl.google.com/android/repository/")):
        raise ValueError("Unexpected dependency source")
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
        target = Path(tmp) / "download"
        subprocess.run(["curl", "-fsSL", "--retry", "5", "--retry-max-time", "180",
                        "--connect-timeout", "15", "--max-time", "240",
                        "--proto", "=https", "--proto-redir", "=https",
                        url, "-o", str(target)], check=True)
        verify(target, expected)
        target.replace(path)

def prefetch(root, offline=False):
    life = (root / "CarLife-Phone-Lib").is_dir()
    cache = root / ("sdk/.deps" if life else ".deps")
    lock = root / ("sdk/robolectric.lock" if life else "integration/robolectric.lock")
    checks = root / ("sdk/tests.sha256" if life else "dependencies.sha256")
    if life:
        specs = ["junit/junit/4.13.2/junit-4.13.2", "org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3"]
    else:
        specs = (root / "dependencies").read_text().splitlines()
    hashes = {Path(name).name: digest for digest, name in
              (line.split() for line in checks.read_text().splitlines() if line.strip())}
    names = {Path(spec).name + ".jar" for spec in specs}
    if names != hashes.keys():
        raise ValueError("Dependency source and checksum lists differ")
    for spec in specs:
        name = Path(spec).name + ".jar"
        fetch(MAVEN + spec + ".jar", cache / name, hashes[name], offline)
    for digest, url in (line.split() for line in lock.read_text().splitlines() if line.strip()):
        fetch(url, cache / "robo" / url.rsplit("/", 1)[1], digest, offline)
    fetch(GOOGLE + "com/android/tools/r8/8.7.18/r8-8.7.18.jar", cache / "r8.jar",
          "58366f77067207c39a17d469de7b05701d2877212a9c55201bcb0af43e59e903", offline)
    fetch(MAVEN + "org/robolectric/android-all/15-robolectric-12650502/android-all-15-robolectric-12650502.jar",
          cache / "android.jar", "6c0670454f6fcee9f1b17aa393e81d71bf26e7e6ae7c5777ed3924b062191d5b", offline)
    api = cache / "api35.jar"
    if api.exists() or api.is_symlink():
        verify(api, API_SHA)
    else:
        if offline:
            raise ValueError("Offline Android API dependency missing")
        archive = cache / "platform.zip"
        fetch(PLATFORM, archive, PLATFORM_SHA, offline)
        with tempfile.TemporaryDirectory(dir=cache) as tmp:
            target = Path(tmp) / "api35.jar"
            with zipfile.ZipFile(archive) as z, z.open("android-35/android.jar") as src, target.open("wb") as dst:
                import shutil
                shutil.copyfileobj(src, dst)
            verify(target, API_SHA)
            target.replace(api)
    print("Locked SDK dependency cache verified" + (" (offline)" if offline else ""))

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    prefetch(Path(__file__).resolve().parents[1], args.offline)
