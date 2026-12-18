"""QA-37 API compatibility: compare public JVM signatures of two class trees.

Usage: qa37_api.py OLD_DIR NEW_DIR LABEL [ALLOWED_REMOVALS_FILE]
Each DIR holds extracted .class files. Only public classes count. A member of a public class that is gone in NEW is a
removal; removals must be listed in ALLOWED_REMOVALS_FILE (one signature per line, '#' comments) or the check fails.
Enum constants must be identical. Additions are reported.
"""
import pathlib
import subprocess
import sys


def api(root):
    root = pathlib.Path(root)
    names = sorted(str(p.relative_to(root))[:-6].replace("/", ".") for p in root.rglob("*.class"))
    out = {}
    for i in range(0, len(names), 200):
        text = subprocess.run(["javap", "-public", "-cp", str(root), *names[i:i + 200]],
                              check=True, capture_output=True, text=True).stdout
        cls = None
        for line in text.splitlines():
            if line.startswith("Compiled from"):
                continue
            if not line.startswith(" ") and line.endswith("{"):
                head = line[:-1].strip()
                cls = head if head.startswith("public ") else None
                if cls:
                    out[cls] = set()
            elif line.strip() == "}":
                cls = None
            elif cls:
                out[cls].add(line.strip())
    return out


def key(head):
    # "public final class a.b.C extends ..." -> "a.b.C"
    words = head.split()
    for i, w in enumerate(words):
        if w in ("class", "interface", "enum") or w.endswith("interface"):
            return words[i + 1].split("<")[0]
    return head


old_dir, new_dir, label = sys.argv[1:4]
allowed = set()
if len(sys.argv) > 4:
    allowed = {l.strip() for l in open(sys.argv[4]) if l.strip() and not l.startswith("#")}
old = {key(h): (h, m) for h, m in api(old_dir).items()}
new = {key(h): (h, m) for h, m in api(new_dir).items()}
removed, added, enums = [], [], []
for name, (head, members) in sorted(old.items()):
    if name not in new:
        removed.append(f"class {name}")
        continue
    nhead, nmembers = new[name]
    for m in sorted(members - nmembers):
        removed.append(f"{name}: {m}")
    for m in sorted(nmembers - members):
        added.append(f"{name}: {m}")
    if " enum " in f" {head} ":
        consts = lambda ms: sorted(x for x in ms if x.startswith("public static final " + name + " "))
        if consts(members) != consts(nmembers):
            enums.append(name)
for name in sorted(new.keys() - old.keys()):
    added.append(f"class {name}")
unexpected = [r for r in removed if r not in allowed]
print(f"QA-37 {label}: {len(old)} public classes before, {len(new)} after; {len(added)} additions, "
      f"{len(removed)} removals ({len(removed) - len(unexpected)} allowed), {len(enums)} enum changes")
for a in added:
    print(f"  + {a}")
for r in removed:
    print(f"  - {r}" + ("" if r in allowed else "   <-- NOT ALLOWED"))
stale = sorted(allowed - set(removed))
if unexpected or enums or stale:
    sys.exit(f"QA-37 {label} FAIL: unexpected removals {unexpected}, enum changes {enums}, stale allowances {stale}")
