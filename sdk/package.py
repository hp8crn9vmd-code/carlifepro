"""Assemble a resource-free AAR without changing any compiler-generated class or metadata bytes."""
import io
import sys
from pathlib import Path
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

def put(archive, name, data):
    item = ZipInfo(name, (1980, 1, 1, 0, 0, 0))
    item.external_attr = 0o100644 << 16
    archive.writestr(item, data, compress_type=ZIP_DEFLATED)

def contents(source):
    with ZipFile(source) as jar:
        return {name: jar.read(name) for name in jar.namelist()}

def package(stage, output, inputs):
    originals = {"libs/" + jar.name: jar for jar in inputs}
    originals["classes.jar"] = stage / "classes.jar"
    entries = set()
    with ZipFile(output, "w") as aar:
        put(aar, "AndroidManifest.xml", Path("AndroidManifest.xml").read_bytes())
        put(aar, "R.txt", b"")
        for member, path in originals.items():
            files = contents(path)
            data = path.read_bytes()
            # Two CLI modules can have the same default name. Preserve their payloads
            # but namespace the Kotlin lookup paths to avoid Android resource conflicts.
            metadata = "META-INF/main.kotlin_module"
            if metadata in files:
                files["META-INF/carlifepro_" + path.stem + ".kotlin_module"] = files.pop(metadata)
                buf = io.BytesIO()
                with ZipFile(buf, "w") as jar:
                    for name, payload in files.items():
                        put(jar, name, payload)
                data = buf.getvalue()
            duplicate = entries.intersection(files) - {"META-INF/MANIFEST.MF"}
            if duplicate:
                raise ValueError(f"Duplicate packaged resources or classes: {duplicate}")
            entries.update(files)
            put(aar, member, data)
    with ZipFile(output) as aar:
        for member, path in originals.items():
            actual = contents(io.BytesIO(aar.read(member)))
            key = "META-INF/carlifepro_" + path.stem + ".kotlin_module"
            if key in actual:
                actual["META-INF/main.kotlin_module"] = actual.pop(key)
            if actual != contents(path):
                raise ValueError(f"Changed bytes or entries in {member}")

if __name__ == "__main__":
    directory, destination, *libraries = map(Path, sys.argv[1:])
    package(directory, directory / "sdk.zip", libraries)
    (directory / "sdk.zip").replace(destination)
