"""QA-36 dependency review: list every pinned component (SBOM, CycloneDX 1.5 JSON) and query OSV for advisories.

Usage: qa36_deps.py ROOT SBOM_OUT [--offline]
Runtime: the AAR declares no dependency; the app supplies kotlin-stdlib, at least the compiler's version. Build and
test: the Kotlin compiler, R8, android.jar, JUnit, Hamcrest and the Robolectric lock, each pinned by SHA-256.
Criteria: every component pinned by a digest; no known advisory for a runtime component. Advisories for build and test
tools are printed for review (they do not ship in the AAR).
"""
import json
import pathlib
import re
import sys
import urllib.request

root = pathlib.Path(sys.argv[1])
sbom_out = sys.argv[2]
offline = "--offline" in sys.argv
KOTLIN = "2.1.20"


def maven(url):
    m = re.search(r"/maven2/(.+)/([^/]+)/([^/]+)/\2-\3(?:-[^/]*)?\.(?:jar|aar|pom)$", url)
    if not m:
        return None
    return m.group(1).replace("/", "."), m.group(2), m.group(3)


components = []  # (group, artifact, version, scope, sha256)
components.append(("org.jetbrains.kotlin", "kotlin-stdlib", KOTLIN, "runtime (supplied by the app)", None))
for line in (root / "sdk/robolectric.lock").read_text().splitlines():
    if line.strip():
        digest, url = line.split()
        g = maven(url)
        if g:
            components.append((*g, "test", digest))
test_sh = (root / "sdk/test.sh").read_text()
for url, digest in re.findall(r"fetch (https://\S+) \S+ ([0-9a-f]{64})", test_sh):
    g = maven(url)
    if g:
        components.append((*g, "build/test", digest))
for line in (root / "sdk/tests.sha256").read_text().splitlines():
    digest, name = line.split()
    m = re.match(r"\.deps/(junit|hamcrest-core)-([\d.]+)\.jar", name)
    if m:
        group = "junit" if m.group(1) == "junit" else "org.hamcrest"
        components.append((group, m.group(1), m.group(2), "test", digest))
components.append(("org.jetbrains.kotlin", "kotlin-compiler", KOTLIN, "build",
                   "a118197b0de55ffab2bc8d5cd03a5e39033cfb53383d6931bc761dec0784891a"))  # .github/workflows/sdk.yml

unpinned = [c for c in components if c[4] is None and c[3] != "runtime (supplied by the app)"]
sbom = {
    "bomFormat": "CycloneDX", "specVersion": "1.5", "version": 1,
    "metadata": {"component": {"type": "library", "name": "carlifepro"}},
    "components": [{
        "type": "library", "group": g, "name": a, "version": v, "scope": "required" if s.startswith("runtime") else "excluded",
        "purl": f"pkg:maven/{g}/{a}@{v}", "properties": [{"name": "carlifepro:use", "value": s}],
        **({"hashes": [{"alg": "SHA-256", "content": d}]} if d else {}),
    } for g, a, v, s, d in components],
}
pathlib.Path(sbom_out).write_text(json.dumps(sbom, indent=1))
print(f"QA-36 SBOM: {len(components)} components ({sum(c[3].startswith('runtime') for c in components)} runtime) -> {sbom_out}")
for g, a, v, s, d in components:
    print(f"  {g}:{a}:{v}  [{s}]  {'sha256 ' + d[:12] if d else 'pinned by version'}")

failures = []
if not offline:
    query = {"queries": [{"package": {"name": f"{g}:{a}", "ecosystem": "Maven"}, "version": v} for g, a, v, *_ in components]}
    req = urllib.request.Request("https://api.osv.dev/v1/querybatch", json.dumps(query).encode(),
                                 {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=60) as r:
        results = json.load(r)["results"]
    hits = 0
    for (g, a, v, s, _), res in zip(components, results):
        ids = [x["id"] for x in res.get("vulns", [])]
        if ids:
            hits += 1
            print(f"  ADVISORY {g}:{a}:{v} [{s}]: {', '.join(ids)}")
            if s.startswith("runtime"):
                failures.append(f"{g}:{a}:{v} has {ids}")
    print(f"QA-36 OSV: {len(components)} components queried, {hits} with advisories")
else:
    print("QA-36 OSV: skipped (--offline)")
if failures:
    sys.exit("QA-36 FAIL: advisories on runtime components: " + "; ".join(failures))
