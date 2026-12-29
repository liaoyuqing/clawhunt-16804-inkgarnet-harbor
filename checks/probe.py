#!/usr/bin/env python3
"""Boot probe run inside the grader container after a cold start."""
import asyncio, json, os, socket, sys, time, urllib.request
import psycopg, pymysql, nats

SERVICES = {"scriptd": "http://scriptd:8081", "margind": "http://margind:8082", "hearthd": "http://hearthd:8083"}

def main():
    out = {"ok": False, "services": {}, "checks": {}}
    for name, base in SERVICES.items():
        try:
            with urllib.request.urlopen(base + "/health", timeout=5) as r:
                body = json.loads(r.read().decode())
            out["services"][name] = {"http": r.status, "status": body.get("status")}
            out["checks"]["health_" + name] = (r.status == 200 and body.get("status") == "ok")
        except Exception as e:
            out["services"][name] = {"error": str(e)[:200]}
            out["checks"]["health_" + name] = False
    try:
        with psycopg.connect(host="postgres", port=5432, dbname="inkgarnet", user="inkgarnet", password=os.environ.get("PG_PASSWORD", "inkgarnet"), connect_timeout=5) as c:
            out["checks"]["postgres"] = c.execute("select 1").fetchone()[0] == 1
    except Exception as e:
        out["checks"]["postgres"] = False
        out["postgres_error"] = str(e)[:200]
    try:
        m = pymysql.connect(host="mariadb", port=3306, user="root", password="root", connect_timeout=5)
        cur = m.cursor(); cur.execute("select 1"); out["checks"]["mariadb"] = cur.fetchone()[0] == 1; m.close()
    except Exception as e:
        out["checks"]["mariadb"] = False
        out["mariadb_error"] = str(e)[:200]
    async def nats_probe():
        nc = await nats.connect("nats://nats:4222", connect_timeout=5)
        js = nc.jetstream()
        try:
            info = await js.stream_info("INKGARNET")
            ok = info is not None
        except Exception:
            ok = False
        await nc.close()
        return ok
    try:
        out["checks"]["nats_stream"] = asyncio.run(nats_probe())
    except Exception as e:
        out["checks"]["nats_stream"] = False
        out["nats_error"] = str(e)[:200]
    try:
        s = socket.create_connection(("1.1.1.1", 443), timeout=2)
        s.close()
        out["checks"]["egress_blocked"] = False
    except Exception:
        out["checks"]["egress_blocked"] = True
    out["ok"] = all(out["checks"].values())
    out["generated_at"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    print(json.dumps(out, indent=2))
    return 0 if out["ok"] else 1

if __name__ == "__main__":
    sys.exit(main())