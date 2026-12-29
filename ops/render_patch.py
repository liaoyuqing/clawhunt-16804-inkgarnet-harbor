#!/usr/bin/env python3
"""Render solution/reference.patch from starter-src -> reference-src and verify it applies."""
import difflib
import os
import shutil
import subprocess
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REL = "environment/app/src/main/kotlin/inkgarnet"
FILES = ["Scriptd.kt", "Margind.kt", "Hearthd.kt", "Migration.kt", "OutboxRelay.kt"]


def main():
    chunks = []
    for name in FILES:
        old = open(os.path.join(ROOT, "solution", "starter-src", name), encoding="utf-8").read()
        new = open(os.path.join(ROOT, "solution", "reference-src", name), encoding="utf-8").read()
        if not old.endswith("\n"):
            old += "\n"
        if not new.endswith("\n"):
            new += "\n"
        old = old.splitlines(keepends=True)
        new = new.splitlines(keepends=True)
        chunks.extend(difflib.unified_diff(old, new, fromfile="a/" + REL + "/" + name, tofile="b/" + REL + "/" + name, n=3))
    out = os.path.join(ROOT, "solution", "reference.patch")
    with open(out, "w", encoding="utf-8", newline="\n") as fh:
        fh.write("".join(chunks))
    # verify: apply to a scratch copy of the starter tree and compare with reference-src
    tmp = tempfile.mkdtemp(prefix="ig-patch-")
    try:
        app = os.path.join(ROOT, "environment", "app")
        target = os.path.join(tmp, "environment", "app")
        shutil.copytree(app, target)
        r = subprocess.run(["git", "apply", os.path.join(ROOT, "solution", "reference.patch")],
                           cwd=tmp, capture_output=True, text=True)
        if r.returncode != 0:
            print("PATCH_APPLY_FAILED", r.stderr[-800:])
            return 1
        for name in FILES:
            applied = open(os.path.join(target, "src", "main", "kotlin", "inkgarnet", name), encoding="utf-8").read()
            expected = open(os.path.join(ROOT, "solution", "reference-src", name), encoding="utf-8").read()
            if applied != expected:
                print("PATCH_MISMATCH", name)
                return 1
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    print("PATCH_OK files=%d bytes=%d" % (len(FILES), len("".join(chunks))))
    return 0


if __name__ == "__main__":
    sys.exit(main())
