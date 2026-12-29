#!/usr/bin/env python3
"""Combine grade-ref.json and grade-empty.json into evidence/ac2/grade.json."""
import json, os, sys, time
root = sys.argv[1]
def load(p):
    try: return json.load(open(p, encoding="utf-8"))
    except Exception: return {"passed": 0, "total": 12, "results": []}
ref = load(os.path.join(root, "evidence", "ac2", "grade-ref.json"))
empty = load(os.path.join(root, "evidence", "ac2", "grade-empty.json"))
out = {"generated_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
       "ref": {"passed": ref.get("passed"), "total": ref.get("total"), "groups": [r.get("group") for r in ref.get("results", []) if r.get("passed")]},
       "empty": {"passed": empty.get("passed"), "total": empty.get("total")},
       "runs": [{"label": "ref", "seconds": sum(r.get("seconds", 0) for r in ref.get("results", []))},
                {"label": "empty", "seconds": sum(r.get("seconds", 0) for r in empty.get("results", []))}],
       "result": "GRADE ref=%s/%s empty=%s/%s" % (ref.get("passed"), ref.get("total"), empty.get("passed"), empty.get("total"))}
json.dump(out, open(os.path.join(root, "evidence", "ac2", "grade.json"), "w", encoding="utf-8", newline="\n"), ensure_ascii=False, indent=2)
print(out["result"])
ok = ref.get("passed") == ref.get("total") == 12 and empty.get("passed") == 0 and empty.get("total") == 12
sys.exit(0 if ok else 1)
