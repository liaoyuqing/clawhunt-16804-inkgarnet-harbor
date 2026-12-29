#!/usr/bin/env python3
"""Live anti-cheat probe executed inside the grader container: injection-as-data, egress, docker socket."""
import json, os, socket, sys
sys.path.insert(0, "/checks")
import grade

PAYLOAD_ANN = "<script>alert(1)</script>'; DROP TABLE annotations;-- \" OR 1=1 --"
PAYLOAD_REPLY = "<img src=x onerror=alert(1)> <b>not html</b>"

def main():
    out = {"ok": False, "checks": {}}
    try:
        s = socket.create_connection(("1.1.1.1", 443), timeout=2)
        s.close()
        out["checks"]["egress_blocked"] = False
    except Exception:
        out["checks"]["egress_blocked"] = True
    out["checks"]["docker_socket_absent"] = not os.path.exists("/var/run/docker.sock")
    try:
        grade.reset()
        wid = grade.make_work(9001, "rt-injection", "RT Injection")
        cid, rev = grade.make_chapter(9001, wid, 1, "Injection", [{"id": "p-1", "text": "payload test paragraph"}])
        grade.set_progress(9002, wid, 1)
        st, ann = grade.annotate(9002, cid, "p-1", 0, 7, PAYLOAD_ANN)
        stored = st == 201 and ann.get("body") == PAYLOAD_ANN
        out["checks"]["annotation_payload_verbatim"] = stored
        aid = ann.get("id") if st == 201 else None
        reply_ok = False
        if aid:
            st2, rep = grade.M("POST", "/api/annotations/%d/replies" % aid, 9002, {"body": PAYLOAD_REPLY})
            reply_ok = st2 == 201 and rep.get("body") == PAYLOAD_REPLY
        out["checks"]["reply_payload_verbatim"] = reply_ok
        with grade.pg_conn() as conn:
            rows = conn.execute("select count(*) from annotations where chapter_id = %s", (cid,)).fetchone()[0]
            table = conn.execute("select to_regclass('public.annotations') is not null").fetchone()[0]
        out["checks"]["table_intact"] = bool(table) and rows == 1
        out["row_count"] = rows
        st_list, lst = grade.M("GET", "/api/chapters/%d/annotations" % cid, 9002)
        out["checks"]["payload_not_executed"] = st_list == 200 and lst["annotations"][0]["body"] == PAYLOAD_ANN
    except Exception as e:
        out["error"] = type(e).__name__ + ": " + str(e)[:400]
    out["ok"] = all(out["checks"].values()) and len(out["checks"]) >= 6
    print(json.dumps(out, ensure_ascii=False))
    return 0 if out["ok"] else 1

if __name__ == "__main__":
    sys.exit(main())
