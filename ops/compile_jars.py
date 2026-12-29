#!/usr/bin/env python3
"""Compile starter and reference jars in the ig-builder container into build/jars/."""
import hashlib, json, os, shutil, subprocess, sys, time
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BUILD = os.path.join(ROOT, "build")
BUILDER = "ig-builder"

def run(cmd, timeout=900):
    p = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    return p.returncode, (p.stdout or "") + (p.stderr or "")

def ensure_builder():
    rc, out = run(["docker", "inspect", "-f", "{{.State.Running}}", BUILDER], 30)
    if rc != 0:
        rc, out = run(["docker", "run", "-d", "--name", BUILDER, "-v", BUILD + ":/work", "-e", "GRADLE_USER_HOME=/work/gradle-home",
                       "-w", "/work/src-ref", "gradle:8.10-jdk21", "sleep", "infinity"], 120)
        if rc != 0: raise SystemExit("cannot create builder: " + out[-400:])
    elif out.strip() != "true":
        rc, out = run(["docker", "start", BUILDER], 60)
        if rc != 0: raise SystemExit("cannot start builder: " + out[-400:])

def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""): h.update(chunk)
    return h.hexdigest()

def main():
    ensure_builder()
    app = os.path.join(ROOT, "environment", "app")
    manifest = {}
    for variant in ("empty", "ref"):
        dst = os.path.join(BUILD, "src-" + ("starter" if variant == "empty" else "ref"))
        if os.path.isdir(dst): shutil.rmtree(dst)
        shutil.copytree(app, dst)
        if variant == "ref":
            kdir = os.path.join(dst, "src", "main", "kotlin", "inkgarnet")
            src = os.path.join(ROOT, "solution", "reference-src")
            for n in os.listdir(src):
                if n.endswith(".kt"): shutil.copy2(os.path.join(src, n), os.path.join(kdir, n))
        work = "/work/src-" + ("starter" if variant == "empty" else "ref")
        rc, out = run(["docker", "exec", BUILDER, "bash", "-c", "cd %s && gradle jar copyRuntime -q" % work], 900)
        if rc != 0:
            print("BUILD_FAILED variant=%s\n%s" % (variant, out[-2000:]))
            return 1
        jdir = os.path.join(BUILD, "jars", variant)
        os.makedirs(jdir, exist_ok=True)
        shutil.copy2(os.path.join(dst, "build", "libs", "app.jar"), os.path.join(jdir, "app.jar"))
        manifest[variant] = {"sha256": sha256(os.path.join(jdir, "app.jar")), "bytes": os.path.getsize(os.path.join(jdir, "app.jar"))}
        if variant == "ref":
            rdir = os.path.join(BUILD, "jars", "runtime")
            os.makedirs(rdir, exist_ok=True)
            for n in os.listdir(rdir): os.remove(os.path.join(rdir, n))
            src_r = os.path.join(dst, "build", "runtime")
            for n in os.listdir(src_r): shutil.copy2(os.path.join(src_r, n), os.path.join(rdir, n))
        print("built variant=%s sha256=%s bytes=%s" % (variant, manifest[variant]["sha256"], manifest[variant]["bytes"]))
    manifest["generated_at"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    with open(os.path.join(BUILD, "jars", "manifest.json"), "w", encoding="utf-8", newline="\n") as fh:
        json.dump(manifest, fh, indent=2)
    return 0

if __name__ == "__main__":
    sys.exit(main())
