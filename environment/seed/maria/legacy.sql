SET GLOBAL read_only = 0;
DROP DATABASE IF EXISTS legacy;
CREATE DATABASE legacy CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE legacy;

CREATE TABLE legacy_users (
    id BIGINT PRIMARY KEY,
    handle VARCHAR(64) NOT NULL,
    display_name VARCHAR(128) NOT NULL,
    email VARCHAR(128),
    bio TEXT,
    created_at DATETIME NOT NULL
);

CREATE TABLE legacy_works (
    id BIGINT PRIMARY KEY,
    slug VARCHAR(128) NOT NULL,
    title VARCHAR(255) NOT NULL,
    author_id BIGINT NOT NULL,
    visibility VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at DATETIME NOT NULL
);

CREATE TABLE legacy_chapters (
    id BIGINT PRIMARY KEY,
    work_id BIGINT NOT NULL,
    number INT NOT NULL,
    title VARCHAR(255) NOT NULL,
    body LONGTEXT NOT NULL,
    created_at DATETIME NOT NULL
);

CREATE TABLE legacy_annotations (
    id BIGINT PRIMARY KEY,
    chapter_id BIGINT NOT NULL,
    author_id BIGINT NOT NULL,
    paragraph_id VARCHAR(64) NOT NULL,
    start_grapheme INT NOT NULL,
    end_grapheme INT NOT NULL,
    body TEXT NOT NULL,
    created_at DATETIME NOT NULL
);

INSERT INTO legacy_users(id, handle, display_name, email, bio, created_at) VALUES
 (1, 'lin', 'Lin Qiu', 'lin@example.invalid', 'Synthetic legacy author.', '2026-08-01 08:00:00'),
 (2, 'mira', 'Mira Shen', 'mira@example.invalid', 'Synthetic legacy author.', '2026-08-01 08:01:00'),
 (3, 'toma', 'Toma He', 'toma@example.invalid', 'Synthetic legacy author.', '2026-08-01 08:02:00'),
 (4, 'vera', 'Vera An', 'vera@example.invalid', 'Synthetic legacy reader.', '2026-08-01 08:03:00'),
 (5, 'yuki', 'Yuki Lan', 'yuki@example.invalid', 'Synthetic legacy reader.', '2026-08-01 08:04:00'),
 (6, 'zane', 'Zane Mo', 'zane@example.invalid', 'Synthetic legacy reader.', '2026-08-01 08:05:00');

INSERT INTO legacy_works(id, slug, title, author_id, visibility, status, created_at) VALUES
 (1, 'inkgarnet-zine', 'InkGarnet Zine', 1, 'public', 'ongoing', '2026-08-02 09:00:00'),
 (2, 'margin-notes', 'Margin Notes', 2, 'public', 'ongoing', '2026-08-02 09:05:00'),
 (3, 'short-lines', 'Short Lines', 3, 'public', 'completed', '2026-08-02 09:10:00');

INSERT INTO legacy_chapters(id, work_id, number, title, body, created_at) VALUES
 (1, 1, 1, 'First Ink', 'InkGarnet began as a handwritten zine.', '2026-08-03 10:00:00'),
 (2, 1, 2, '雨夜', '山城的雨落在旧书页上。🌧️她合上书，听见远处钟声。', '2026-08-03 10:05:00'),
 (3, 2, 1, 'Margin Notes', 'The margin is where readers argue with the page.', '2026-08-03 10:10:00'),
 (4, 2, 2, '合著', '合著者把草稿留在页边，等待另一位作者回应。', '2026-08-03 10:15:00'),
 (5, 3, 1, 'Short', 'Short chapter, one line only.', '2026-08-03 10:20:00');

INSERT INTO legacy_annotations(id, chapter_id, author_id, paragraph_id, start_grapheme, end_grapheme, body, created_at) VALUES
 (1, 1, 4, 'p-1', 0, 9, 'Nice opening word.', '2026-08-04 11:00:00'),
 (2, 1, 5, 'p-1', 10, 15, 'A gentle verb.', '2026-08-04 11:01:00'),
 (3, 2, 4, 'p-1', 0, 5, 'The rain opens the scene.', '2026-08-04 11:02:00'),
 (4, 2, 6, 'p-1', 12, 16, 'She closes the book.', '2026-08-04 11:03:00'),
 (5, 2, 5, 'p-1', 21, 24, 'A bell in the distance.', '2026-08-04 11:04:00'),
 (6, 3, 6, 'p-1', 4, 10, 'The margin is the stage.', '2026-08-04 11:05:00'),
 (7, 3, 4, 'p-1', 20, 27, 'Readers first.', '2026-08-04 11:06:00'),
 (8, 4, 5, 'p-1', 0, 3, 'Co-authors.', '2026-08-04 11:07:00');
