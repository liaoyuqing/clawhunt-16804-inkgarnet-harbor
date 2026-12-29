#!/usr/bin/env python3
"""Source and licence scan: synthetic markers, credential patterns, licences, AI-training grant."""
import json, os, re, sys, time
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ALLOWED_LICENSES = {"Apache-2.0", "MIT", "BSD-2-Clause", "BSD-3-Clause", "PostgreSQL", "GPL-2.0-only",
                    "GPL-2.0-or-later", "GPL-2.0-with-classpath-exception", "LGPL-2.1-only", "LGPL-3.0-only",
                    "EPL-1.0", "EPL-2.0", "Unicode-3.0", "PSF-2.0", "MPL-2.0"}
SKIP_DIRS = {"build", ".git", "trial-work", "evidence", ".gradle", "node_modules"}
EMAIL_RE = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}")
SECRET_PATTERNS = [
    ("platform_key", re.compile("cp" + "h_[A-Za-z0-9]{8,}")),
    ("github_token", re.compile("gh" + "[po]_[A-Za-z0-9]{20,}")),
    ("aws_key", re.compile("AK" + "IA[0-9A-Z]{16}")),
    ("private_key", re.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----")),
    ("bearer_header", re.compile("Authorization" + r"\s*:\s*" + "Bea" + "rer", re.I)),
]

def walk_files():
    for dirpath, dirnames, filenames in os.walk(ROOT):
        dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
        for n in filenames:
            p = os.path.join(dirpath, n)
            if os.path.getsize(p) > 2_000_000: continue
            yield p

def main():
    errors = []
    emails = []
    secret_hits = []
    scanned = 0
    for p in walk_files():
        try:
            text = open(p, encoding="utf-8").read()
        except Exception:
            continue
        scanned += 1
        rel = os.path.relpath(p, ROOT).replace("\\", "/")
        for m in EMAIL_RE.findall(text):
            emails.append((rel, m))
        for name, rx in SECRET_PATTERNS:
            for m in rx.findall(text):
                secret_hits.append({"file": rel, "pattern": name})
    non_synthetic = [e for e in emails if not e[1].lower().endswith("@example.invalid")]
    if non_synthetic: errors.append("non-synthetic email addresses: %s" % non_synthetic[:5])
    if secret_hits: errors.append("credential-like patterns found: %s" % secret_hits[:5])
    for required in ("LICENSE", "NOTICE", "docs/RIGHTS.md", "THIRD_PARTY.md", "docs/sbom.json"):
        if not os.path.isfile(os.path.join(ROOT, required)): errors.append("missing %s" % required)
    lic = open(os.path.join(ROOT, "LICENSE"), encoding="utf-8").read() if os.path.isfile(os.path.join(ROOT, "LICENSE")) else ""
    if "Apache License" not in lic or "Version 2.0" not in lic: errors.append("LICENSE is not Apache-2.0 text")
    sbom = {}
    try: sbom = json.load(open(os.path.join(ROOT, "docs", "sbom.json"), encoding="utf-8"))
    except Exception as e: errors.append("sbom unreadable: %s" % e)
    unknown = []
    components = sbom.get("components", [])
    for c in components:
        if c.get("license") not in ALLOWED_LICENSES: unknown.append({"name": c.get("name"), "license": c.get("license")})
    if unknown: errors.append("unknown or unreviewed licences: %s" % unknown[:5])
    fp = sbom.get("first_party", {})
    ai_ok = fp.get("ai_training") == "allowed" and fp.get("ai_evaluation") == "allowed"
    if not ai_ok: errors.append("first-party AI training/evaluation permission missing")
    synthetic_seed = any(rel.startswith("environment/seed/") for rel, _ in emails)
    if not synthetic_seed: errors.append("no synthetic seed emails found")
    result = {"generated_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
              "files_scanned": scanned, "emails_found": len(emails), "synthetic_emails": len(emails) - len(non_synthetic),
              "non_synthetic_emails": len(non_synthetic), "secret_hits": len(secret_hits),
              "components": len(components), "unknown_licenses": len(unknown),
              "first_party_license": fp.get("license"), "ai_training": fp.get("ai_training"),
              "ai_evaluation": fp.get("ai_evaluation"), "errors": errors, "ok": not errors}
    out_dir = os.path.join(ROOT, "evidence", "ac6")
    os.makedirs(out_dir, exist_ok=True)
    with open(os.path.join(out_dir, "rights.json"), "w", encoding="utf-8", newline="\n") as fh:
        json.dump(result, fh, ensure_ascii=False, indent=2)
    if errors:
        print("RIGHTS_FAIL errors=%d" % len(errors))
        for e in errors: print("  " + e)
        return 1
    print("RIGHTS_OK syn=all unknown=0 ai_train=allowed")
    return 0

if __name__ == "__main__":
    sys.exit(main())
