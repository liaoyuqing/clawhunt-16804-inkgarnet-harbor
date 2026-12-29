-- Frozen legacy MariaDB schema (MySQL 5.7 compatible, used by MariaDB 10.6)
CREATE TABLE legacy_users (
    id BIGINT PRIMARY KEY, handle VARCHAR(64) NOT NULL, display_name VARCHAR(128) NOT NULL,
    email VARCHAR(128), bio TEXT, created_at DATETIME NOT NULL
);
CREATE TABLE legacy_works (
    id BIGINT PRIMARY KEY, slug VARCHAR(128) NOT NULL, title VARCHAR(255) NOT NULL,
    author_id BIGINT NOT NULL, visibility VARCHAR(16) NOT NULL, status VARCHAR(16) NOT NULL,
    created_at DATETIME NOT NULL
);
CREATE TABLE legacy_chapters (
    id BIGINT PRIMARY KEY, work_id BIGINT NOT NULL, number INT NOT NULL,
    title VARCHAR(255) NOT NULL, body LONGTEXT NOT NULL, created_at DATETIME NOT NULL
);
CREATE TABLE legacy_annotations (
    id BIGINT PRIMARY KEY, chapter_id BIGINT NOT NULL, author_id BIGINT NOT NULL,
    paragraph_id VARCHAR(64) NOT NULL, start_grapheme INT NOT NULL, end_grapheme INT NOT NULL,
    body TEXT NOT NULL, created_at DATETIME NOT NULL
);
