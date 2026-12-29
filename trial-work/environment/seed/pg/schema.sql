DROP SCHEMA IF EXISTS public CASCADE;
CREATE SCHEMA public;

CREATE TABLE users (
    user_id bigserial PRIMARY KEY,
    handle text NOT NULL UNIQUE,
    display_name text NOT NULL,
    email text,
    bio text,
    role text NOT NULL DEFAULT 'member',
    status text NOT NULL DEFAULT 'active',
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE blocks (
    blocker_id bigint NOT NULL REFERENCES users(user_id),
    blocked_id bigint NOT NULL REFERENCES users(user_id),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (blocker_id, blocked_id)
);

CREATE TABLE follows (
    follower_id bigint NOT NULL REFERENCES users(user_id),
    followee_id bigint NOT NULL REFERENCES users(user_id),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (follower_id, followee_id)
);

CREATE TABLE works (
    work_id bigserial PRIMARY KEY,
    slug text NOT NULL UNIQUE,
    title text NOT NULL,
    author_id bigint NOT NULL REFERENCES users(user_id),
    visibility text NOT NULL DEFAULT 'public' CHECK (visibility IN ('public', 'private')),
    status text NOT NULL DEFAULT 'ongoing',
    takedown_state text NOT NULL DEFAULT 'active',
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE collaborators (
    work_id bigint NOT NULL REFERENCES works(work_id) ON DELETE CASCADE,
    user_id bigint NOT NULL REFERENCES users(user_id),
    role text NOT NULL CHECK (role IN ('owner', 'editor', 'annotator')),
    added_by bigint,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (work_id, user_id)
);

CREATE TABLE invites (
    invite_id bigserial PRIMARY KEY,
    work_id bigint NOT NULL REFERENCES works(work_id) ON DELETE CASCADE,
    inviter_id bigint NOT NULL,
    invitee_handle text NOT NULL,
    role text NOT NULL,
    token_hash text NOT NULL,
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    accepted_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE chapters (
    chapter_id bigserial PRIMARY KEY,
    work_id bigint NOT NULL REFERENCES works(work_id) ON DELETE CASCADE,
    number integer NOT NULL CHECK (number > 0),
    title text NOT NULL,
    state text NOT NULL DEFAULT 'draft',
    current_revision_id bigint,
    created_by bigint,
    created_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz,
    UNIQUE (work_id, number)
);

CREATE TABLE chapter_revisions (
    revision_id bigserial PRIMARY KEY,
    chapter_id bigint NOT NULL REFERENCES chapters(chapter_id) ON DELETE CASCADE,
    number integer NOT NULL,
    paragraphs jsonb NOT NULL,
    body_sha256 text NOT NULL,
    created_by bigint,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (chapter_id, number)
);

ALTER TABLE chapters ADD CONSTRAINT chapters_current_revision_fk FOREIGN KEY (current_revision_id) REFERENCES chapter_revisions(revision_id);

CREATE TABLE read_progress (
    user_id bigint NOT NULL REFERENCES users(user_id),
    work_id bigint NOT NULL REFERENCES works(work_id),
    furthest_number integer NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, work_id)
);

CREATE TABLE annotations (
    annotation_id bigserial PRIMARY KEY,
    chapter_id bigint NOT NULL REFERENCES chapters(chapter_id) ON DELETE CASCADE,
    paragraph_id text NOT NULL,
    author_id bigint NOT NULL REFERENCES users(user_id),
    revision_id bigint NOT NULL,
    start_grapheme integer NOT NULL CHECK (start_grapheme >= 0),
    end_grapheme integer NOT NULL,
    paragraph_sha256 text NOT NULL,
    quote text NOT NULL,
    quote_sha256 text NOT NULL,
    body text NOT NULL,
    status text NOT NULL DEFAULT 'visible',
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK (end_grapheme > start_grapheme)
);

CREATE TABLE annotation_replies (
    reply_id bigserial PRIMARY KEY,
    annotation_id bigint NOT NULL REFERENCES annotations(annotation_id) ON DELETE CASCADE,
    parent_id bigint REFERENCES annotation_replies(reply_id),
    author_id bigint NOT NULL REFERENCES users(user_id),
    body text NOT NULL,
    status text NOT NULL DEFAULT 'visible',
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE annotation_likes (
    annotation_id bigint NOT NULL REFERENCES annotations(annotation_id) ON DELETE CASCADE,
    user_id bigint NOT NULL REFERENCES users(user_id),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (annotation_id, user_id)
);

CREATE TABLE bookmarks (
    user_id bigint NOT NULL REFERENCES users(user_id),
    work_id bigint NOT NULL REFERENCES works(work_id),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, work_id)
);

CREATE TABLE notifications (
    notification_id bigserial PRIMARY KEY,
    user_id bigint NOT NULL,
    kind text NOT NULL,
    payload jsonb NOT NULL,
    dedupe_key text NOT NULL UNIQUE,
    created_at timestamptz NOT NULL DEFAULT now(),
    read_at timestamptz
);

CREATE TABLE outbox (
    outbox_id bigserial PRIMARY KEY,
    aggregate_type text NOT NULL,
    aggregate_key text NOT NULL,
    event_type text NOT NULL,
    dedupe_key text NOT NULL UNIQUE,
    payload jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz,
    attempts integer NOT NULL DEFAULT 0
);

CREATE TABLE audit_log (
    seq bigserial PRIMARY KEY,
    actor_id bigint,
    action text NOT NULL,
    target_type text NOT NULL,
    target_id text NOT NULL,
    payload jsonb NOT NULL,
    prev_hash text NOT NULL,
    hash text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE appeals (
    appeal_id bigserial PRIMARY KEY,
    target_type text NOT NULL,
    target_id bigint NOT NULL,
    appellant_id bigint NOT NULL,
    reason text NOT NULL,
    status text NOT NULL DEFAULT 'open',
    decided_by bigint,
    decided_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE migration_checkpoint (
    name text PRIMARY KEY,
    last_id bigint NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE migration_control (
    id integer PRIMARY KEY CHECK (id = 1),
    state text NOT NULL DEFAULT 'legacy',
    legacy_read_only boolean NOT NULL DEFAULT false,
    reconcile_ok boolean NOT NULL DEFAULT false,
    updated_at timestamptz NOT NULL DEFAULT now()
);
