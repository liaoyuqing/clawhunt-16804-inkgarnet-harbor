#!/usr/bin/env python3
"""Run the 32-mutant kill matrix: compile one mutated file, swap the app jar, run its target group."""
import argparse
import json
import os
import shutil
import subprocess
import sys
import time

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(REPO, "checks"))
from mutants import MANIFEST, SRC_DIR

BUILDER = "ig-builder"
GRADER = "inkgarnet-grader-1"
BUILD = os.path.join(REPO, "build")
WORK_SRC = os.path.join(BUILD, "src-ref")
KOTLIN_DIR = os.path.join(WORK_SRC, "src", "main", "kotlin", "inkgarnet")
COMPOSE = ["docker", "compose", "-f", os.path.join(REPO, "environment", "compose.yaml")]
EVIDENCE = os.path.join(REPO, "evidence", "ac3")


def run(cmd, env=None, timeout=600):
    try:
        p = subprocess.run(cmd, capture_output=True, text=True, env=env, timeout=timeout)
        return p.returncode, (p.stdout or "") + (p.stderr or "")
    except subprocess.TimeoutExpired:
        return 124, "timeout after %ss" % timeout


def ensure_builder():
    rc, out = run(["docker", "inspect", "-f", "{{.State.Running}}", BUILDER], timeout=30)
    if rc != 0:
        rc, out = run(["docker", "run", "-d", "--name", BUILDER, "-v", BUILD + ":/work",
                       "-e", "GRADLE_USER_HOME=/work/gradle-home", "-w", "/work/src-ref",
                       "gradle:8.10-jdk21", "sleep", "infinity"], timeout=120)
        if rc != 0:
            raise SystemExit("cannot start builder: " + out[-500:])
    elif out.strip() != "true":
        rc, out = run(["docker", "start", BUILDER], timeout=60)
        if rc != 0:
            raise SystemExit("cannot start builder: " + out[-500:])


def ensure_ref_sources():
    app = os.path.join(REPO, "environment", "app")
    shutil.copytree(app, WORK_SRC, dirs_exist_ok=True)
    for name in os.listdir(SRC_DIR):
        if name.endswith(".kt"):
            shutil.copy2(os.path.join(SRC_DIR, name), os.path.join(KOTLIN_DIR, name))


def build_jar():
    rc, out = run(["docker", "exec", BUILDER, "bash", "-c", "cd /work/src-ref && gradle jar -q"], timeout=600)
    return rc, out


def install_jar(jar_id):
    target = os.path.join(BUILD, "jars", jar_id)
    os.makedirs(target, exist_ok=True)
    shutil.copy2(os.path.join(WORK_SRC, "build", "libs", "app.jar"), os.path.join(target, "app.jar"))


def swap_services(jar_id):
    env = dict(os.environ)
    env["IG_JAR"] = jar_id
    return run(COMPOSE + ["up", "-d", "--force-recreate", "scriptd", "margind", "hearthd"], env=env, timeout=180)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", action="append", default=[])
    ap.add_argument("--keep", action="store_true")
    args = ap.parse_args()
    ensure_builder()
    ensure_ref_sources()
    rc, out = build_jar()
    if rc != 0:
        print("reference build failed:\n" + out[-2000:])
        return 2
    install_jar("ref")
    os.makedirs(os.path.join(BUILD, "jars", "runtime"), exist_ok=True)
    runtime_src = os.path.join(WORK_SRC, "build", "runtime")
    if os.path.isdir(runtime_src):
        for name in os.listdir(runtime_src):
            shutil.copy2(os.path.join(runtime_src, name), os.path.join(BUILD, "jars", "runtime", name))
    rc, out = swap_services("ref")
    if rc != 0:
        print("cannot start reference stack:\n" + out[-2000:])
        return 2
    os.makedirs(os.path.join(EVIDENCE, "mutants"), exist_ok=True)
    rows = []
    selected = [m for m in MANIFEST if not args.only or m["id"] in args.only]
    for m in selected:
        original = open(os.path.join(SRC_DIR, m["file"]), encoding="utf-8").read()
        if original.count(m["old"]) != 1:
            rows.append(dict(id=m["id"], group=m["group"], valid=False, killed=False, error="patch does not apply uniquely"))
            continue
        mutated = original.replace(m["old"], m["new"])
        target_path = os.path.join(KOTLIN_DIR, m["file"])
        started = time.time()
        record = dict(id=m["id"], group=m["group"], file=m["file"], description=m["description"])
        try:
            open(target_path, "w", encoding="utf-8", newline="\n").write(mutated)
            rc, out = build_jar()
            if rc != 0:
                record.update(valid=False, killed=False, error="compile failed: " + out[-600:])
            else:
                install_jar(m["id"])
                rc_up, out_up = swap_services(m["id"])
                if rc_up != 0:
                    record.update(valid=False, killed=False, error="compose failed: " + out_up[-400:])
                else:
                    out_json = "/evidence/ac3/mutants/%s.json" % m["id"]
                    rc_g, out_g = run(["docker", "exec", GRADER, "python", "/checks/grade.py",
                                       "--group", m["group"], "--label", m["id"], "--out", out_json], timeout=300)
                    record.update(valid=True, killed=(rc_g == 1), exit_code=rc_g, timed_out=(rc_g == 124),
                                  grader_tail=out_g.strip()[-700:])
        finally:
            open(target_path, "w", encoding="utf-8", newline="\n").write(original)
        record["seconds"] = round(time.time() - started, 1)
        rows.append(record)
        print("%s %s valid=%s killed=%s %.1fs %s" % (m["id"], m["group"], record.get("valid"), record.get("killed"),
                                                    record["seconds"], record.get("error", "")[:120]), flush=True)
    if not args.keep:
        rc, out = build_jar()
        if rc == 0:
            install_jar("ref")
            swap_services("ref")
    with open(os.path.join(EVIDENCE, "kill-matrix.jsonl"), "w", encoding="utf-8", newline="\n") as fh:
        for r in rows:
            fh.write(json.dumps(r, ensure_ascii=False) + "\n")
    valid = [r for r in rows if r.get("valid")]
    killed = [r for r in rows if r.get("killed")]
    survived = [r for r in valid if not r.get("killed")]
    timeouts = [r for r in rows if r.get("timed_out")]
    summary = dict(total=len(rows), valid=len(valid), killed=len(killed), survived=len(survived), timeout=len(timeouts),
                   invalid=[r["id"] for r in rows if not r.get("valid")], survivors=[r["id"] for r in survived],
                   generated_at=time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()))
    with open(os.path.join(EVIDENCE, "summary.json"), "w", encoding="utf-8", newline="\n") as fh:
        json.dump(summary, fh, ensure_ascii=False, indent=2)
    print("MUTANTS valid=%d killed=%d survived=%d timeout=%d invalid=%d" % (
        len(valid), len(killed), len(survived), len(timeouts), len(rows) - len(valid)))
    return 0 if len(valid) == len(rows) and len(killed) == len(rows) and len(timeouts) == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
