# Third-party components

All third-party components are used unmodified. Versions, licences and source URLs
come from the pinned images and Maven/PyPI coordinates in build.gradle.kts and
environment/docker; the generated SBOM is docs/sbom.json and the full runtime jar
hash list is docs/runtime-jars.json.

| Component | Version | Kind | Licence | Source | Image / notes |
| --- | --- | --- | --- | --- | --- |
| postgres | 18 | container-image | PostgreSQL | https://hub.docker.com/_/postgres | sha256:6ffe8a1f493d... |
| mariadb | 10.6 | container-image | GPL-2.0-only | https://hub.docker.com/_/mariadb | sha256:75079c0fb968... |
| nats | 2.11-alpine | container-image | Apache-2.0 | https://hub.docker.com/_/nats | sha256:e4bf19f15fd3... |
| temurin-jre | 21-jre | container-image | GPL-2.0-with-classpath-exception | https://hub.docker.com/_/eclipse-temurin | sha256:29a28010cbba... |
| gradle-builder | 8.10-jdk21 | container-image | Apache-2.0 | https://hub.docker.com/_/gradle | sha256:963d59f7f227... |
| python-grader | 3.11-slim | container-image | PSF-2.0 | https://hub.docker.com/_/python | sha256:460ebf263e48... |
| kotlin-stdlib | 2.0.21 | library | Apache-2.0 | https://kotlinlang.org/ | resolved from Maven/PyPI |
| ktor-server-core | 3.0.1 | library | Apache-2.0 | https://ktor.io/ | resolved from Maven/PyPI |
| ktor-server-netty | 3.0.1 | library | Apache-2.0 | https://ktor.io/ | resolved from Maven/PyPI |
| ktor-server-status-pages | 3.0.1 | library | Apache-2.0 | https://ktor.io/ | resolved from Maven/PyPI |
| jackson-databind | 2.18.0 | library | Apache-2.0 | https://github.com/FasterXML/jackson | resolved from Maven/PyPI |
| postgresql-jdbc | 42.7.4 | library | BSD-2-Clause | https://jdbc.postgresql.org/ | resolved from Maven/PyPI |
| mariadb-java-client | 3.5.0 | library | LGPL-2.1-only | https://github.com/mariadb-corporation/mariadb-connector-j | resolved from Maven/PyPI |
| HikariCP | 6.0.0 | library | Apache-2.0 | https://github.com/brettwooldridge/HikariCP | resolved from Maven/PyPI |
| icu4j | 76.1 | library | Unicode-3.0 | https://icu.unicode.org/ | resolved from Maven/PyPI |
| jnats | 2.20.4 | library | Apache-2.0 | https://github.com/nats-io/nats.java | resolved from Maven/PyPI |
| logback-classic | 1.5.12 | library | EPL-1.0 | https://logback.qos.ch/ | resolved from Maven/PyPI |
| psycopg | 3.2.3 | library | LGPL-3.0-only | https://www.psycopg.org/ | resolved from Maven/PyPI |
| pymysql | 1.1.1 | library | MIT | https://github.com/PyMySQL/PyMySQL | resolved from Maven/PyPI |
| nats-py | 2.9.0 | library | Apache-2.0 | https://github.com/nats-io/nats.py | resolved from Maven/PyPI |
| regex | 2024.11.6 | library | Apache-2.0 | https://github.com/mrabarnett/mrab-regex | resolved from Maven/PyPI |

No third-party code is copied into this repository. The PHP/Symfony legacy
reference under environment/legacy is first-party synthetic code written for
this task, not an upstream distribution.
