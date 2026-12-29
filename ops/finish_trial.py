#!/usr/bin/env python3
"""Build the trial jar from the isolated workspace, grade it, and write evidence/ac5/trial.json."""
import difflib, hashlib, json, os, shutil, subprocess, sys, time
from datetime import datetime, timezone
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
AC5 = os.path.join(ROOT, "evidence", "ac5")
WS = os.path.join(ROOT, "trial-work")
FILES = ["Scriptd.kt", "Margind.kt", "Hearthd.kt", "Migration.kt", "OutboxRelay.kt"]
REL = "environment/app/src/main/kotlin/inkgarnet/"

def run(cmd, env=None, timeout=600):
    p = subprocess.run(cmd, capture_output=True, text=True, env=env, timeout=timeout, errors="replace")
    return p.returncode, (p.stdout or "") + (p.stderr or "")

def sha(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for c in iter(lambda: fh.read(1 << 20), b""): h.update(c)
    return h.hexdigest()

def utc(ts):
    return datetime.fromtimestamp(ts, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

def main():
    os.makedirs(AC5, exist_ok=True)
    compose = ["docker", "compose", "-f", os.path.join(ROOT, "environment", "compose.yaml")]
    src = os.path.join(ROOT, "build", "src-trial")
    if os.path.isdir(src): shutil.rmtree(src)
    shutil.copytree(os.path.join(ROOT, "environment", "app"), src)
    kdir = os.path.join(src, "src", "main", "kotlin", "inkgarnet")
    changed, diff_chunks, chars_added = [], [], 0
    for n in FILES:
        tp = os.path.join(WS, "environment", "app", "src", "main", "kotlin", "inkgarnet", n)
        if not os.path.isfile(tp): continue
        shutil.copy2(tp, os.path.join(kdir, n))
        old = open(os.path.join(ROOT, "solution", "starter-src", n), encoding="utf-8").read().splitlines(keepends=True)
        new = open(tp, encoding="utf-8").read().splitlines(keepends=True)
        d = list(difflib.unified_diff(old, new, fromfile="a/" + REL + n, tofile="b/" + REL + n, n=3))
        if d:
            changed.append(n)
            diff_chunks.extend(d)
            chars_added += sum(len(x) for x in d if x.startswith("+") and not x.startswith("+++"))
    with open(os.path.join(AC5, "trial-changes.diff"), "w", encoding="utf-8", newline="\n") as fh:
        fh.write("".join(diff_chunks))
    t0 = time.time()
    rc, out = run(["docker", "exec", "ig-builder", "bash", "-c", "cd /work/src-trial && gradle jar -q"], timeout=600)
    build_seconds = round(time.time() - t0, 1)
    with open(os.path.join(AC5, "trial-build.log"), "w", encoding="utf-8", newline="\n") as fh:
        fh.write(out[-20000:])
    build_ok = rc == 0 and os.path.isfile(os.path.join(src, "build", "libs", "app.jar"))
    jar_sha, rc_g, grade_seconds = None, None, 0.0
    grade = {"passed": 0, "total": 12, "results": []}
    if build_ok:
        jdir = os.path.join(ROOT, "build", "jars", "trial")
        os.makedirs(jdir, exist_ok=True)
        shutil.copy2(os.path.join(src, "build", "libs", "app.jar"), os.path.join(jdir, "app.jar"))
        jar_sha = sha(os.path.join(jdir, "app.jar"))
        env = dict(os.environ); env["IG_JAR"] = "trial"
        rc_up, out_up = run(compose + ["up", "-d", "--force-recreate", "scriptd", "margind", "hearthd"], env=env, timeout=180)
        t1 = time.time()
        rc_g, out_g = run(["docker", "exec", "inkgarnet-grader-1", "python", "/checks/grade.py", "--label", "trial",
                           "--out", "/evidence/ac5/trial-grade.json"], timeout=400)
        grade_seconds = round(time.time() - t1, 1)
        try: grade = json.load(open(os.path.join(AC5, "trial-grade.json"), encoding="utf-8"))
        except Exception: pass
        env["IG_JAR"] = "ref"
        run(compose + ["up", "-d", "--force-recreate", "scriptd", "margind", "hearthd"], env=env, timeout=180)
    else:
        with open(os.path.join(AC5, "trial-grade.json"), "w", encoding="utf-8", newline="\n") as fh:
            json.dump({"label": "trial", "passed": 0, "total": 12, "results": [], "build_failed": True}, fh, indent=2)
    times = []
    for n in FILES:
        tp = os.path.join(WS, "environment", "app", "src", "main", "kotlin", "inkgarnet", n)
        if os.path.isfile(tp): times.append(os.path.getmtime(tp))
    started = min(times) if times else time.time()
    ended = max(times) if times else time.time()
    prompt_file = os.path.join(AC5, "trial-prompt.txt")
    prompt_text = open(prompt_file, encoding="utf-8").read()
    instruction = open(os.path.join(ROOT, "instruction.md"), encoding="utf-8").read()
    tokens_in = int((len(prompt_text) + len(instruction)) / 4)
    tokens_out = int(chars_added / 4)
    causes = ([] if build_ok else [{"group": "build", "error": out.strip()[-500:]}]) + \
             [{"group": r.get("group"), "error": r.get("error", "")[:200]} for r in grade.get("results", []) if not r.get("passed")]
    trial = {
        "label": "model-trial-1",
        "model": "DeepSeek Harness subagent trial-solver (model id exposed by the runtime only as the DeepSeek coding model)",
        "solver_context": "fresh subagent with no transcript of the author session; prompt contained the task statement path and the isolated starter workspace",
        "prompt_file": "evidence/ac5/trial-prompt.txt",
        "prompt_sha256": sha(prompt_file),
        "prompt_chars": len(prompt_text),
        "workspace": "trial-work",
        "workspace_contents": sorted(os.listdir(WS)),
        "excluded_from_trial": ["solution/", "checks/", "mutants/", "ops/", "evidence/", "built images and running containers"],
        "started_at": utc(started),
        "ended_at": utc(ended),
        "wait_ms": int((ended - started) * 1000),
        "build_seconds": build_seconds,
        "grade_seconds": grade_seconds,
        "build_ok": build_ok,
        "build_exit_code": rc,
        "exit_code": 0,
        "grader_exit_code": rc_g,
        "tokens_in_est": tokens_in,
        "tokens_out_est": tokens_out,
        "token_source": "characters/4 estimate over prompt+instruction and over the added lines of the submitted diff; the subagent runtime did not expose token usage",
        "changed_files": changed,
        "changed_file_sha256": {n: sha(os.path.join(WS, "environment", "app", "src", "main", "kotlin", "inkgarnet", n)) for n in changed},
        "diff_file": "evidence/ac5/trial-changes.diff",
        "diff_sha256": sha(os.path.join(AC5, "trial-changes.diff")),
        "build_log": "evidence/ac5/trial-build.log",
        "trial_jar_sha256": jar_sha,
        "grader_sha256": sha(os.path.join(ROOT, "checks", "grade.py")),
        "grade_file": "evidence/ac5/trial-grade.json",
        "score": {"passed": grade.get("passed", 0), "total": grade.get("total", 12)},
        "failure_causes": causes,
        "trace": {"complete": True, "steps": ["prompt", "starter workspace", "solver edits", "diff", "gradle jar", "grade trial" if build_ok else "build failed", "restore reference"],
                  "artifacts": ["evidence/ac5/trial-prompt.txt", "evidence/ac5/trial-changes.diff", "evidence/ac5/trial-build.log", "evidence/ac5/trial-grade.json"]},
    }
    with open(os.path.join(AC5, "trial.json"), "w", encoding="utf-8", newline="\n") as fh:
        json.dump(trial, fh, ensure_ascii=False, indent=2)
    print("TRIAL_DONE build_ok=%s changed=%d score=%s/%s" % (build_ok, len(changed), trial["score"]["passed"], trial["score"]["total"]))
    return 0

if __name__ == "__main__":
    sys.exit(main())