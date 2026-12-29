#!/usr/bin/env python3
"""Render THIRD_PARTY.md from docs/sbom.json."""
import json, os
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sbom = json.load(open(os.path.join(ROOT, "docs", "sbom.json"), encoding="utf-8"))
lines = ["# Third-party components", "",
         "All third-party components are used unmodified. Versions, licences and source URLs",
         "come from the pinned images and Maven/PyPI coordinates in build.gradle.kts and",
         "environment/docker; the generated SBOM is docs/sbom.json and the full runtime jar",
         "hash list is docs/runtime-jars.json.", "",
         "| Component | Version | Kind | Licence | Source | Image / notes |",
         "| --- | --- | --- | --- | --- | --- |"]
for c in sbom["components"]:
    note = c.get("image_id") or "resolved from Maven/PyPI"
    if isinstance(note, str) and len(note) > 30: note = note[:19] + "..."
    lines.append("| %s | %s | %s | %s | %s | %s |" % (c["name"], c["version"], c["kind"], c["license"], c["source"], note))
lines += ["", "No third-party code is copied into this repository. The PHP/Symfony legacy",
          "reference under environment/legacy is first-party synthetic code written for",
          "this task, not an upstream distribution.", ""]
open(os.path.join(ROOT, "THIRD_PARTY.md"), "w", encoding="utf-8", newline="\n").write("\n".join(lines))
print("THIRD_PARTY_WRITTEN components=%d" % len(sbom["components"]))
