#!/usr/bin/env python3
"""Build docs/sbom.json and docs/runtime-jars.json from the built jars and pinned images."""
import hashlib, json, os, subprocess, time
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

IMAGES = [
    ("postgres", "postgres:18", "https://hub.docker.com/_/postgres", "PostgreSQL"),
    ("mariadb", "mariadb:10.6", "https://hub.docker.com/_/mariadb", "GPL-2.0-only"),
    ("nats", "nats:2.11-alpine", "https://hub.docker.com/_/nats", "Apache-2.0"),
    ("temurin-jre", "eclipse-temurin:21-jre", "https://hub.docker.com/_/eclipse-temurin", "GPL-2.0-with-classpath-exception"),
    ("gradle-builder", "gradle:8.10-jdk21", "https://hub.docker.com/_/gradle", "Apache-2.0"),
    ("python-grader", "python:3.11-slim", "https://hub.docker.com/_/python", "PSF-2.0"),
]
LIBS = [
    ("kotlin-stdlib", "2.0.21", "https://kotlinlang.org/", "Apache-2.0"),
    ("ktor-server-core", "3.0.1", "https://ktor.io/", "Apache-2.0"),
    ("ktor-server-netty", "3.0.1", "https://ktor.io/", "Apache-2.0"),
    ("ktor-server-status-pages", "3.0.1", "https://ktor.io/", "Apache-2.0"),
    ("jackson-databind", "2.18.0", "https://github.com/FasterXML/jackson", "Apache-2.0"),
    ("postgresql-jdbc", "42.7.4", "https://jdbc.postgresql.org/", "BSD-2-Clause"),
    ("mariadb-java-client", "3.5.0", "https://github.com/mariadb-corporation/mariadb-connector-j", "LGPL-2.1-only"),
    ("HikariCP", "6.0.0", "https://github.com/brettwooldridge/HikariCP", "Apache-2.0"),
    ("icu4j", "76.1", "https://icu.unicode.org/", "Unicode-3.0"),
    ("jnats", "2.20.4", "https://github.com/nats-io/nats.java", "Apache-2.0"),
    ("logback-classic", "1.5.12", "https://logback.qos.ch/", "EPL-1.0"),
    ("psycopg", "3.2.3", "https://www.psycopg.org/", "LGPL-3.0-only"),
    ("pymysql", "1.1.1", "https://github.com/PyMySQL/PyMySQL", "MIT"),
    ("nats-py", "2.9.0", "https://github.com/nats-io/nats.py", "Apache-2.0"),
    ("regex", "2024.11.6", "https://github.com/mrabarnett/mrab-regex", "Apache-2.0"),
]

def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""): h.update(chunk)
    return h.hexdigest()

def image_info(tag):
    p = subprocess.run(["docker", "image", "inspect", tag], capture_output=True, text=True)
    if p.returncode != 0: return {}
    data = json.loads(p.stdout)[0]
    return {"image_id": data.get("Id"), "repo_digests": data.get("RepoDigests", [])}

def main():
    components = []
    for name, tag, source, lic in IMAGES:
        info = image_info(tag)
        components.append({"name": name, "version": tag.split(":")[-1], "kind": "container-image", "source": source,
                           "license": lic, "image_ref": tag, "image_id": info.get("image_id"),
                           "repo_digests": info.get("repo_digests", [])})
    for name, ver, source, lic in LIBS:
        components.append({"name": name, "version": ver, "kind": "library", "source": source, "license": lic})
    runtime_dir = os.path.join(ROOT, "build", "jars", "runtime")
    jars = []
    if os.path.isdir(runtime_dir):
        for n in sorted(os.listdir(runtime_dir)):
            if n.endswith(".jar"):
                jars.append({"file": n, "sha256": sha256_file(os.path.join(runtime_dir, n))})
    os.makedirs(os.path.join(ROOT, "docs"), exist_ok=True)
    with open(os.path.join(ROOT, "docs", "runtime-jars.json"), "w", encoding="utf-8", newline="\n") as fh:
        json.dump({"count": len(jars), "jars": jars}, fh, indent=2)
    sbom = {
        "generated_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "format": "InkGarnet-SBOM-1",
        "first_party": {"name": "InkGarnet task materials (instruction, seeds, legacy reference, starter, reference solution, grader, docs)",
                        "license": "Apache-2.0", "ai_training": "allowed", "ai_evaluation": "allowed", "redistribution": "allowed"},
        "components": components,
        "runtime_jars_file": "docs/runtime-jars.json",
        "runtime_jar_count": len(jars),
    }
    with open(os.path.join(ROOT, "docs", "sbom.json"), "w", encoding="utf-8", newline="\n") as fh:
        json.dump(sbom, fh, ensure_ascii=False, indent=2)
    print("SBOM_WRITTEN components=%d runtime_jars=%d" % (len(components), len(jars)))
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
