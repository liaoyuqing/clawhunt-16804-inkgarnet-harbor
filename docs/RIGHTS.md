# Sources, licences and AI-training authorisation

Every artefact in this repository is first-party synthetic material written for
the InkGarnet task. It may be used for AI model training, evaluation,
modification and redistribution under Apache-2.0 (see `LICENSE`, `NOTICE`).

| Material | Origin | Licence / authorisation |
| --- | --- | --- |
| task statement, README, docs, plan | written for this task | Apache-2.0, AI training/evaluation/rewrite allowed |
| legacy PHP/Symfony reference code | written for this task (not an upstream copy) | Apache-2.0 |
| Kotlin starter, reference solution, SQL schemas, seeds | written for this task | Apache-2.0 |
| checks/grade.py, mutants, ops scripts | written for this task | Apache-2.0 |
| accounts, e-mails, works, chapters, annotations | synthetic, generated | Apache-2.0; e-mails use example.invalid |
| runtime images (PostgreSQL, MariaDB, NATS, Temurin, Gradle, Python) | third-party, unmodified | listed in THIRD_PARTY.md and docs/sbom.json |

No real production data, valid credentials, personal information or third-party
content that cannot be redistributed is included. Textual content of the
fictional works was authored for this task; it does not reproduce any existing
book, article or lyrics.

The stack runs with `network_mode: internal`; the grader never reaches the
public internet. Images and Maven/PyPI dependencies are fetched once at image
build time; the runtime uses only local images and the cached classpath.
