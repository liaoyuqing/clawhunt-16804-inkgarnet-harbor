#!/usr/bin/env python3
"""InkGarnet black-box grader. Twelve groups over HTTP, PostgreSQL, MariaDB and NATS."""
import argparse
import asyncio
import concurrent.futures
import hashlib
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request

import psycopg
import pymysql
import nats as natslib
import regex

SCRIPTD = os.environ.get("IG_SCRIPTD", "http://scriptd:8081")
MARGIND = os.environ.get("IG_MARGIND", "http://margind:8082")
HEARTHD = os.environ.get("IG_HEARTHD", "http://hearthd:8083")
NATS_URL = os.environ.get("NATS_URL", "nats://nats:4222")
PG = dict(host=os.environ.get("PG_HOST", "postgres"), port=int(os.environ.get("PG_PORT", "5432")),
          dbname=os.environ.get("PG_DB", "inkgarnet"), user=os.environ.get("PG_USER", "inkgarnet"),
          password=os.environ.get("PG_PASSWORD", "inkgarnet"))
MARIA = dict(host=os.environ.get("MARIA_HOST", "mariadb"), port=int(os.environ.get("MARIA_PORT", "3306")),
             user=os.environ.get("MARIA_USER", "root"), password=os.environ.get("MARIA_PASSWORD", "root"),
             charset="utf8mb4", autocommit=True)
SEED = os.environ.get("IG_SEED", "/seed")


def call(base, method, path, uid=None, body=None, timeout=20):
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(base + path, data=data, method=method)
    if body is not None:
        req.add_header("Content-Type", "application/json")
    if uid is not None:
        req.add_header("X-User-Id", str(uid))
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            text = r.read().decode("utf-8")
            return r.status, (json.loads(text) if text else {})
    except urllib.error.HTTPError as e:
        text = e.read().decode("utf-8")
        try:
            return e.code, json.loads(text)
        except Exception:
            return e.code, {"raw": text}


def S(method, path, uid=None, body=None):
    return call(SCRIPTD, method, path, uid, body)


def M(method, path, uid=None, body=None):
    return call(MARGIND, method, path, uid, body)


def H(method, path, uid=None, body=None):
    return call(HEARTHD, method, path, uid, body)


def pg_conn():
    return psycopg.connect(**PG, autocommit=True)


def maria_conn():
    return pymysql.connect(**MARIA)


def split_sql(text):
    out = []
    for part in text.split(";"):
        lines = [ln for ln in part.splitlines() if not ln.strip().startswith("--")]
        stmt = "\n".join(lines).strip()
        if stmt:
            out.append(stmt)
    return out


def reset():
    base = int(time.time() * 1000) % 80000000 + 1000000
    with maria_conn() as m:
        cur = m.cursor()
        for stmt in split_sql(open(os.path.join(SEED, "maria", "legacy.sql"), encoding="utf-8").read()):
            cur.execute(stmt)
    with pg_conn() as c:
        for stmt in split_sql(open(os.path.join(SEED, "pg", "schema.sql"), encoding="utf-8").read()):
            c.execute(stmt)
        for stmt in split_sql(open(os.path.join(SEED, "pg", "seed.sql"), encoding="utf-8").read()):
            c.execute(stmt)
        for seq, col in (("works", "work_id"), ("chapters", "chapter_id"), ("chapter_revisions", "revision_id"),
                         ("annotations", "annotation_id"), ("annotation_replies", "reply_id")):
            c.execute("select setval(pg_get_serial_sequence(%s, %s), %s, true)", (seq, col, base))

    async def purge():
        nc = await natslib.connect(NATS_URL)
        js = nc.jetstream()
        try:
            await js.purge_stream("INKGARNET")
        except Exception:
            pass
        await nc.close()
    try:
        asyncio.run(purge())
    except Exception:
        pass


class Ctx:
    def __init__(self, group, name):
        self.group = group
        self.name = name
        self.checks = []

    def ok(self, cond, label, detail=""):
        ok = bool(cond)
        self.checks.append({"label": label, "ok": ok, "detail": str(detail)[:400]})
        if not ok:
            raise AssertionError(label + ((": " + str(detail)) if detail != "" else ""))

    def eq(self, actual, expected, label):
        self.ok(actual == expected, label, "expected=%r actual=%r" % (expected, actual))


def wait_for(fn, timeout=10.0, interval=0.2):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = fn()
        if last:
            return last
        time.sleep(interval)
    return last


def make_work(uid, slug, title="Synthetic Work", visibility="public"):
    st, w = S("POST", "/api/works", uid, {"slug": slug, "title": title, "visibility": visibility})
    assert st == 201, ("create work", st, w)
    return w["work_id"]


def make_chapter(uid, wid, number, title, paragraphs, publish=True):
    st, ch = S("POST", "/api/works/%d/chapters" % wid, uid, {"number": number, "title": title})
    assert st == 201, ("create chapter", st, ch)
    cid = ch["chapter_id"]
    st, rev = S("PUT", "/api/chapters/%d/revisions" % cid, uid, {"paragraphs": paragraphs})
    assert st == 201, ("append revision", st, rev)
    if publish:
        st, pub = S("POST", "/api/chapters/%d/publish" % cid, uid, {})
        assert st == 200, ("publish", st, pub)
    return cid, rev


def set_progress(uid, wid, n):
    st, r = S("PUT", "/api/works/%d/progress" % wid, uid, {"furthest_number": n})
    assert st == 200, ("progress", st, r)
    return r


def annotate(uid, cid, pid, start, end, body):
    return M("POST", "/api/chapters/%d/annotations" % cid, uid,
             {"paragraph_id": pid, "start": start, "end": end, "body": body})


def notifications(uid):
    st, r = H("GET", "/api/notifications", uid)
    assert st == 200, (st, r)
    return r.get("notifications", [])


def wait_notification(uid, kind, timeout=10.0, min_count=1):
    def probe():
        items = [n for n in notifications(uid) if n.get("kind") == kind]
        return items if len(items) >= min_count else None
    return wait_for(probe, timeout)


def canon(node):
    return json.dumps(node, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def nats_publish_replay(event, msg_ids):
    async def go():
        nc = await natslib.connect(NATS_URL)
        js = nc.jetstream()
        payload = json.dumps(event, ensure_ascii=False).encode("utf-8")
        for mid in msg_ids:
            await js.publish("inkgarnet.events", payload, headers={"Nats-Msg-Id": mid})
        await nc.flush()
        await nc.close()
    asyncio.run(go())

def g1_order_and_draft(c):
    reset()
    wid = make_work(9001, "g1-work", "G1 Order")
    st, ch1 = S("POST", "/api/works/%d/chapters" % wid, 9001, {"number": 1, "title": "One"})
    c.eq(st, 201, "owner creates chapter 1")
    st, ch2 = S("POST", "/api/works/%d/chapters" % wid, 9001, {"number": 2, "title": "Two"})
    c.eq(st, 201, "owner creates chapter 2")
    st, e = S("POST", "/api/works/%d/chapters" % wid, 9001, {"number": 2, "title": "Duplicate"})
    c.eq(st, 409, "duplicate chapter number is rejected")
    st, e = S("POST", "/api/works/%d/chapters" % wid, 9001, {"number": 0, "title": "Zero"})
    c.eq(st, 400, "non-positive chapter number is rejected")
    st, pub_list = S("GET", "/api/works/%d/chapters" % wid)
    c.ok(st == 200 and len(pub_list["chapters"]) == 0, "draft chapters are hidden from anonymous readers", pub_list)
    st, cl = S("GET", "/api/works/%d/chapters" % wid, 9002)
    c.ok(st == 200 and cl["chapters"] == [], "draft chapters are hidden from other readers", cl)
    st, cc = S("GET", "/api/chapters/%d" % ch1["chapter_id"], 9002)
    c.eq(st, 404, "draft chapter by id is hidden from other readers")
    st, cc = S("GET", "/api/chapters/%d" % ch1["chapter_id"], 9001)
    c.ok(st == 200 and cc["state"] == "draft", "collaborator can read the draft", cc)
    st, ca = S("GET", "/api/works/%d/chapters" % wid, 9001)
    c.ok(st == 200 and len(ca["chapters"]) == 2, "collaborator sees both drafts", ca)
    for cid in (ch1["chapter_id"], ch2["chapter_id"]):
        st, rev = S("PUT", "/api/chapters/%d/revisions" % cid, 9001, {"paragraphs": [{"text": "Body of %d" % cid}]})
        c.eq(st, 201, "append revision")
        st, pub = S("POST", "/api/chapters/%d/publish" % cid, 9001, {})
        c.ok(st == 200 and pub["state"] == "published" and pub["published_at"], "publish sets state and timestamp", pub)
    st, cl = S("GET", "/api/works/%d/chapters" % wid, 9002)
    c.eq([x["number"] for x in cl["chapters"]], [1, 2], "published chapters are ordered by number")
    st, x = S("GET", "/api/works/%d/chapters/2" % wid, 9002)
    c.ok(st == 200 and x["number"] == 2 and x["current_revision"]["paragraphs"][0]["text"] == "Body of %d" % ch2["chapter_id"],
         "published chapter is readable with its revision body", x)


def g2_invites(c):
    reset()
    wid = make_work(9001, "g2-work", "G2 Invites")
    st, inv = S("POST", "/api/works/%d/invites" % wid, 9001, {"handle": "bob", "role": "editor", "ttl_seconds": 3600})
    c.ok(st == 201 and len(inv.get("token", "")) >= 32, "owner creates an invite with a one-time token", inv)
    token, iid = inv["token"], inv["invite_id"]
    with pg_conn() as conn:
        row = conn.execute("select token_hash from invites where invite_id = %s", (iid,)).fetchone()
    c.ok(row[0] == hashlib.sha256(token.encode()).hexdigest() and token not in row[0],
         "database stores only the sha256 token hash", row[0])
    st, e = S("POST", "/api/invites/%d/accept" % iid, 9002, {"token": "0" * 48})
    c.eq(st, 403, "wrong token is refused")
    st, e = S("POST", "/api/invites/%d/accept" % iid, 9003, {"token": token})
    c.eq(st, 403, "invite cannot be accepted by a different handle")
    st, acc = S("POST", "/api/invites/%d/accept" % iid, 9002, {"token": token})
    c.ok(st == 200 and acc.get("accepted") is True, "invitee accepts with the correct token", acc)
    st, e = S("POST", "/api/invites/%d/accept" % iid, 9002, {"token": token})
    c.eq(st, 409, "accepted invite cannot be reused")
    st, ch = S("POST", "/api/works/%d/chapters" % wid, 9002, {"number": 1, "title": "Editor chapter"})
    c.eq(st, 201, "editor collaborator may add chapters")
    st, e = S("POST", "/api/works/%d/invites" % wid, 9002, {"handle": "cora", "role": "editor"})
    c.eq(st, 403, "editor cannot invite")
    st, inv2 = S("POST", "/api/works/%d/invites" % wid, 9001, {"handle": "cora", "role": "annotator"})
    st, r = S("POST", "/api/invites/%d/revoke" % inv2["invite_id"], 9001, {})
    c.ok(st == 200 and r.get("revoked") is True, "owner revokes an invite", r)
    st, e = S("POST", "/api/invites/%d/accept" % inv2["invite_id"], 9003, {"token": inv2["token"]})
    c.eq(st, 410, "revoked invite is refused")
    st, inv3 = S("POST", "/api/works/%d/invites" % wid, 9001, {"handle": "cora", "role": "annotator"})
    with pg_conn() as conn:
        conn.execute("update invites set expires_at = now() - interval '1 hour' where invite_id = %s", (inv3["invite_id"],))
    st, e = S("POST", "/api/invites/%d/accept" % inv3["invite_id"], 9003, {"token": inv3["token"]})
    c.eq(st, 410, "expired invite is refused")
    st, e = S("POST", "/api/works/%d/invites" % wid, 9001, {"handle": "cora", "role": "owner"})
    c.eq(st, 400, "owner role cannot be granted by invite")
    st, inv4 = S("POST", "/api/works/%d/invites" % wid, 9001, {"handle": "cora", "role": "annotator"})
    st, acc = S("POST", "/api/invites/%d/accept" % inv4["invite_id"], 9003, {"token": inv4["token"]})
    c.eq(st, 200, "annotator invite accepted")
    st, e = S("POST", "/api/works/%d/chapters" % wid, 9003, {"number": 2, "title": "Not allowed"})
    c.eq(st, 403, "annotator cannot add chapters")


def g3_revisions(c):
    reset()
    wid = make_work(9001, "g3-work", "G3 Revisions")
    st, ch = S("POST", "/api/works/%d/chapters" % wid, 9001, {"number": 1, "title": "Rev"})
    cid = ch["chapter_id"]
    st, r1 = S("PUT", "/api/chapters/%d/revisions" % cid, 9001, {"paragraphs": [{"text": "alpha"}, {"text": "beta"}]})
    c.ok(st == 201 and r1["number"] == 1 and len(r1["paragraphs"]) == 2, "revision 1 appended", r1)
    p1, p2 = r1["paragraphs"][0]["id"], r1["paragraphs"][1]["id"]
    c.ok(p1 and p2 and p1 != p2 and len(r1["body_sha256"]) == 64, "paragraph ids are generated and body hash is sha256", r1)
    st, r2 = S("PUT", "/api/chapters/%d/revisions" % cid, 9001,
               {"paragraphs": [{"id": p1, "text": "alpha"}, {"text": "gamma"}]})
    c.ok(st == 201 and r2["number"] == 2, "revision 2 appended", r2)
    c.eq(r2["paragraphs"][0]["id"], p1, "unchanged paragraph id is preserved")
    c.ok(r2["paragraphs"][1]["id"] not in (p1, p2), "new paragraph receives a fresh id", r2)
    c.ok(r2["body_sha256"] != r1["body_sha256"], "body hash changes with content")
    st, old = S("GET", "/api/chapters/%d/revisions/1" % cid, 9001)
    c.ok(st == 200 and old["paragraphs"][1]["text"] == "beta" and old["number"] == 1, "old revision is retrievable", old)
    st, e = S("PUT", "/api/chapters/%d/revisions" % cid, 9001,
              {"paragraphs": [{"id": "dup", "text": "x"}, {"id": "dup", "text": "y"}]})
    c.eq(st, 400, "duplicate paragraph ids in one revision are rejected")
    st, e = S("GET", "/api/chapters/%d/revisions/1" % cid, 9002)
    c.eq(st, 404, "reader cannot read revisions of a draft chapter")
    st, pub = S("POST", "/api/chapters/%d/publish" % cid, 9001, {})
    c.eq(st, 200, "chapter published")
    st, old = S("GET", "/api/chapters/%d/revisions/1" % cid, 9002)
    c.ok(st == 200 and old["paragraphs"][1]["text"] == "beta", "published chapter keeps old revisions readable", old)
    wid2 = make_work(9001, "g3-work-2", "G3 Stable")
    ch2 = make_chapter(9001, wid2, 1, "Stable", [{"id": "same", "text": "alpha"}], publish=False)[0]
    st, s1 = S("PUT", "/api/chapters/%d/revisions" % ch2, 9001, {"paragraphs": [{"id": "same", "text": "alpha"}]})
    st, s2 = S("PUT", "/api/chapters/%d/revisions" % ch2, 9001, {"paragraphs": [{"id": "same", "text": "alpha"}]})
    c.ok(st == 201 and s1["body_sha256"] == s2["body_sha256"], "identical bodies hash identically", (s1, s2))
    wid3 = make_work(9001, "g3-work-3", "G3 Race")
    ch3 = make_chapter(9001, wid3, 1, "Race", [{"text": "seed"}], publish=False)[0]

    def add_rev(i):
        return S("PUT", "/api/chapters/%d/revisions" % ch3, 9001, {"paragraphs": [{"id": "same", "text": "race %d" % i}]})
    with concurrent.futures.ThreadPoolExecutor(2) as ex:
        res = list(ex.map(add_rev, [1, 2]))
    c.ok(all(x[0] == 201 for x in res), "two concurrent revisions both succeed", [x[0] for x in res])
    c.eq(sorted(x[1]["number"] for x in res), [2, 3], "concurrent revisions receive distinct consecutive numbers")
    with pg_conn() as conn:
        cnt = conn.execute("select count(*), count(distinct number) from chapter_revisions where chapter_id = %s", (ch3,)).fetchone()
    c.eq(tuple(cnt), (3, 3), "revision numbers are unique in the database")


def g4_graphemes(c):
    reset()
    wid = make_work(9001, "g4-work", "G4 Graphemes")
    family = "\U0001F468\u200D\U0001F469\u200D\U0001F467\u200D\U0001F466"
    flag = "\U0001F1E8\U0001F1F3"
    text = family + "e\u0301" + flag + "x"
    cid, _ = make_chapter(9001, wid, 1, "Emoji", [{"id": "p-em", "text": text}])
    set_progress(9002, wid, 1)
    st, a = annotate(9002, cid, "p-em", 0, 1, "family")
    c.ok(st == 201 and a["quote"] == family and a["start_grapheme"] == 0 and a["end_grapheme"] == 1,
         "ZWJ family emoji is one grapheme", a)
    st, a = annotate(9002, cid, "p-em", 1, 3, "accent and flag")
    c.ok(st == 201 and a["quote"] == "e\u0301" + flag, "combining accent and flag graphemes slice correctly", a)
    st, a = annotate(9002, cid, "p-em", 3, 4, "tail")
    c.ok(st == 201 and a["quote"] == "x", "trailing grapheme slices correctly", a)
    st, e = annotate(9002, cid, "p-em", 0, 5, "too far")
    c.eq(st, 400, "range beyond the paragraph is rejected")
    st, e = annotate(9002, cid, "p-em", 2, 1, "reversed")
    c.eq(st, 400, "reversed range is rejected")
    st, e = annotate(9002, cid, "p-em", -1, 2, "negative")
    c.eq(st, 400, "negative start is rejected")
    st, e = annotate(9002, cid, "p-em", 1, 1, "empty")
    c.eq(st, 400, "empty range is rejected")
    st, e = annotate(9002, cid, "p-em", 0, 1, "")
    c.eq(st, 400, "empty annotation body is rejected")
    st, e = annotate(9002, cid, "nope", 0, 1, "missing paragraph")
    c.eq(st, 404, "unknown paragraph is rejected")
    wid2 = make_work(9001, "g4-work-2", "G4 More")
    cid2, _ = make_chapter(9001, wid2, 1, "Single", [{"id": "p-fam", "text": family}, {"id": "p-c", "text": "e\u0301"}])
    set_progress(9002, wid2, 1)
    st, e = annotate(9002, cid2, "p-fam", 0, 2, "too far for a single cluster")
    c.eq(st, 400, "an emoji cluster cannot be split by code unit or code point")
    st, a = annotate(9002, cid2, "p-c", 0, 1, "accent cluster")
    c.ok(st == 201 and a["quote"] == "e\u0301", "combining sequence is one grapheme", a)
    st, e = annotate(9002, cid2, "p-c", 0, 2, "accent plus nothing")
    c.eq(st, 400, "end past the combining sequence is rejected")
    st, e = annotate(9002, cid2, "p-c", 0, 3, "crossing paragraph boundary")
    c.eq(st, 400, "cross-paragraph range is impossible")


def g5_stale_anchors(c):
    reset()
    wid = make_work(9001, "g5-work", "G5 Anchors")
    cid, r1 = make_chapter(9001, wid, 1, "Anchors",
                           [{"id": "p-a", "text": "hello world"}, {"id": "p-b", "text": "second line"}])
    set_progress(9002, wid, 1)
    st, a1 = annotate(9002, cid, "p-a", 0, 5, "greeting")
    st, a2 = annotate(9002, cid, "p-b", 0, 6, "ordinal")
    c.ok(st == 201, "annotations created on revision 1", (st, a2))
    ann1, ann2 = a1["id"], a2["id"]
    st, r2 = S("PUT", "/api/chapters/%d/revisions" % cid, 9001,
               {"paragraphs": [{"id": "p-a", "text": "hello brave world"}, {"id": "p-b", "text": "second line"}, {"id": "p-c", "text": "third"}]})
    c.ok(st == 201 and r2["number"] == 2, "revision 2 appended", r2)
    st, lst = M("GET", "/api/chapters/%d/annotations" % cid, 9002)
    by_id = {x["id"]: x for x in lst["annotations"]}
    c.ok(st == 200 and by_id[ann1]["status"] == "stale" and by_id[ann1]["stale"] is True, "annotation on edited paragraph becomes stale", by_id.get(ann1))
    c.ok(by_id[ann1]["quote"] == "hello" and by_id[ann1]["start_grapheme"] == 0 and by_id[ann1]["end_grapheme"] == 5,
         "stale annotation keeps its original anchor and quote", by_id.get(ann1))
    c.eq(by_id[ann1]["revision_id"], r1["revision_id"], "stale annotation keeps its original revision")
    c.ok(by_id[ann2]["status"] == "visible" and by_id[ann2]["stale"] is False, "annotation on unchanged paragraph stays fresh", by_id.get(ann2))
    st, d = M("GET", "/api/annotations/%d" % ann1, 9002)
    c.ok(st == 200 and d["status"] == "stale" and d["quote"] == "hello", "direct read shows stale status", d)
    st, old = S("GET", "/api/chapters/%d/revisions/1" % cid, 9001)
    c.ok(old["paragraphs"][0]["text"] == "hello world" and old["paragraphs"][1]["id"] == "p-b", "old revision text and ids remain intact", old)
    st, a3 = annotate(9002, cid, "p-c", 0, 5, "new para")
    c.eq(st, 201, "new paragraph can be annotated after the edit")
    st, r3 = S("PUT", "/api/chapters/%d/revisions" % cid, 9001,
               {"paragraphs": [{"id": "p-a", "text": "hello brave world"}, {"id": "p-b", "text": "second line"}]})
    c.eq(st, 201, "revision 3 removes a paragraph")
    st, d3 = M("GET", "/api/annotations/%d" % a3["id"], 9002)
    c.ok(st == 200 and d3["status"] == "stale", "annotation on removed paragraph becomes stale", d3)


def g6_spoiler_and_progress(c):
    reset()
    A, B, C = 9001, 9002, 9003
    wid = make_work(A, "g6-work", "G6 Spoilers")
    chapters = []
    for n in (1, 2, 3):
        cid, _ = make_chapter(A, wid, n, "Chapter %d" % n, [{"id": "p-1", "text": "chapter %d secret body" % n}])
        chapters.append(cid)
    st, f = H("POST", "/api/users/%d/follow" % A, B, {})
    c.eq(st, 200, "B follows A")
    set_progress(B, wid, 1)
    set_progress(C, wid, 3)
    st, e = annotate(B, chapters[2], "p-1", 0, 7, "too early")
    c.eq(st, 403, "reader cannot annotate an unread chapter")
    st, ann = annotate(C, chapters[2], "p-1", 0, 7, "secret annotation body")
    c.eq(st, 201, "reader with progress can annotate chapter 3")
    ann_id = ann["id"]
    st, lst = M("GET", "/api/chapters/%d/annotations" % chapters[2], B)
    c.ok(st == 200 and lst["annotations"] == [] and lst.get("spoiler_hidden") is True, "spoiler annotations hidden from a reader behind progress", lst)
    c.ok("secret annotation body" not in json.dumps(lst), "hidden list leaks no annotation text")
    st, d = M("GET", "/api/annotations/%d" % ann_id, B)
    c.eq(st, 403, "direct annotation link is refused before progress")
    st, e = M("POST", "/api/annotations/%d/replies" % ann_id, B, {"body": "sneak"})
    c.eq(st, 403, "reader cannot reply to a spoiler annotation")
    note = wait_notification(A, "annotation.created", timeout=10)
    c.ok(note is not None and len(note) >= 1, "author receives an annotation notification", note)
    n0 = note[0]
    c.ok(n0.get("preview_hidden") is True and "secret annotation body" not in json.dumps(n0), "notification preview is hidden before the author reads the chapter", n0)
    st, e = S("PUT", "/api/works/%d/progress" % wid, A, {"furthest_number": 2})
    c.eq(st, 200, "author progress advances to chapter 2")
    st, n1 = H("GET", "/api/notifications/%d" % n0["id"], A)
    c.ok(st == 200 and n1.get("preview_hidden") is True, "preview still hidden at chapter 2", n1)
    st, e = S("PUT", "/api/works/%d/progress" % wid, A, {"furthest_number": 3})
    c.eq(st, 200, "author progress advances to chapter 3")
    st, n2 = H("GET", "/api/notifications/%d" % n0["id"], A)
    c.ok(st == 200 and n2.get("preview_hidden") is False and n2["payload"].get("body") == "secret annotation body",
         "preview is revealed once progress reaches the chapter", n2)
    st, e = S("PUT", "/api/works/%d/progress" % wid, B, {"furthest_number": 2})
    c.eq(st, 200, "progress can advance")
    st, e = S("PUT", "/api/works/%d/progress" % wid, B, {"furthest_number": 1})
    c.eq(st, 409, "progress cannot go backwards")
    st, e = S("PUT", "/api/works/%d/progress" % wid, B, {"furthest_number": 4})
    c.eq(st, 409, "progress cannot exceed the latest published chapter")
    st, lst = M("GET", "/api/chapters/%d/annotations" % chapters[2], B)
    c.ok(st == 200 and lst["annotations"] == [], "annotations still hidden at progress 2", lst)
    set_progress(B, wid, 3)
    st, lst = M("GET", "/api/chapters/%d/annotations" % chapters[2], B)
    c.ok(st == 200 and len(lst["annotations"]) == 1 and lst["annotations"][0]["id"] == ann_id,
         "annotations become visible after progress catches up", lst)
    st, d = M("GET", "/api/annotations/%d" % ann_id, B)
    c.ok(st == 200 and d["body"] == "secret annotation body", "direct link works after progress catches up", d)

def g7_visibility_blocks(c):
    reset()
    A, B, C = 9001, 9002, 9003
    priv = make_work(A, "g7-private", "G7 Private", visibility="private")
    pch, _ = make_chapter(A, priv, 1, "Private chapter", [{"id": "p-1", "text": "private text"}])
    set_progress(A, priv, 1)
    st, pann = annotate(A, pch, "p-1", 0, 7, "private note")
    c.eq(st, 201, "owner annotates the private chapter")
    st, e = S("GET", "/api/works/%d" % priv, B)
    c.eq(st, 404, "private work is hidden from non-collaborators")
    st, e = S("GET", "/api/works/%d/chapters" % priv, B)
    c.eq(st, 404, "private chapter list is hidden from non-collaborators")
    st, e = M("GET", "/api/chapters/%d/annotations" % pch, B)
    c.eq(st, 404, "private annotations list is hidden from non-collaborators")
    st, e = M("GET", "/api/annotations/%d" % pann["id"], B)
    c.ok(st in (403, 404), "private annotation direct link is refused for non-collaborators", st)
    st, e = H("POST", "/api/works/%d/bookmark" % priv, B, {})
    c.eq(st, 404, "private work cannot be bookmarked by a non-collaborator")
    wid = make_work(A, "g7-public", "G7 Public")
    ch, _ = make_chapter(A, wid, 1, "Public chapter", [{"id": "p-1", "text": "public reply text"}])
    set_progress(A, wid, 1)
    set_progress(B, wid, 1)
    set_progress(C, wid, 1)
    st, annA = annotate(A, ch, "p-1", 0, 6, "note by A")
    st, annC = annotate(C, ch, "p-1", 0, 6, "note by C")
    st, annB = annotate(B, ch, "p-1", 0, 6, "note by B")
    c.eq(st, 201, "annotations created by all three readers")
    st, blk = H("POST", "/api/users/%d/block" % A, B, {})
    c.eq(st, 200, "B blocks A")
    st, lst = M("GET", "/api/chapters/%d/annotations" % ch, B)
    ids = [x["id"] for x in lst["annotations"]]
    c.ok(annA["id"] not in ids and annB["id"] in ids and annC["id"] in ids, "block hides the blocked author's annotation in both directions", ids)
    st, e = M("GET", "/api/annotations/%d" % annA["id"], B)
    c.ok(st in (403, 404), "direct link to a blocked author's annotation is refused", st)
    st, lstA = M("GET", "/api/chapters/%d/annotations" % ch, A)
    idsA = [x["id"] for x in lstA["annotations"]]
    c.ok(annB["id"] not in idsA and annA["id"] in idsA, "the blocker also stops seeing the blocked reader's annotations", idsA)
    st, e = H("POST", "/api/users/%d/follow" % B, A, {})
    c.eq(st, 403, "blocked user cannot follow the blocker")
    st, e = H("POST", "/api/users/%d/follow" % A, B, {})
    c.eq(st, 403, "blocker cannot follow the blocked user")
    st, e = H("DELETE", "/api/users/%d/block" % A, B, {})
    c.eq(st, 200, "B removes the block")
    st, lst = M("GET", "/api/chapters/%d/annotations" % ch, B)
    ids = [x["id"] for x in lst["annotations"]]
    c.ok(annA["id"] in ids, "annotations reappear after unblock", ids)


def g8_reply_tree(c):
    reset()
    A, B, C, D = 9001, 9002, 9003, 9004
    wid = make_work(A, "g8-work", "G8 Replies")
    ch, _ = make_chapter(A, wid, 1, "Tree", [{"id": "p-1", "text": "reply tree text"}])
    for uid in (A, B, C, D):
        set_progress(uid, wid, 1)
    st, ann = annotate(C, ch, "p-1", 0, 5, "root annotation")
    ann_id = ann["id"]
    st, r1 = M("POST", "/api/annotations/%d/replies" % ann_id, B, {"body": "b-parent"})
    c.eq(st, 201, "top-level reply")
    st, r2 = M("POST", "/api/annotations/%d/replies" % ann_id, C, {"body": "c-child", "parent_id": r1["id"]})
    c.eq(st, 201, "nested reply")
    st, r3 = M("POST", "/api/annotations/%d/replies" % ann_id, B, {"body": "b-grand", "parent_id": r2["id"]})
    c.eq(st, 201, "third-level reply")
    st, tree = M("GET", "/api/annotations/%d/replies" % ann_id, B)
    c.ok(st == 200 and tree["reply_count"] == 3 and len(tree["replies"]) == 1 and tree["replies"][0]["id"] == r1["id"],
         "reply tree nests under its parent", tree)
    c.eq(tree["replies"][0]["children"][0]["children"][0]["id"], r3["id"], "deep reply keeps its chain")
    st, e = M("DELETE", "/api/replies/%d" % r1["id"], C, {})
    c.eq(st, 403, "only the author or a moderator may delete a reply")
    st, d = M("DELETE", "/api/replies/%d" % r1["id"], B, {})
    c.ok(st == 200 and d.get("tombstone") is True, "deleting a parent keeps a tombstone", d)
    st, tree = M("GET", "/api/annotations/%d/replies" % ann_id, B)
    node = tree["replies"][0]
    c.ok(node["id"] == r1["id"] and node["status"] == "deleted" and node["body"] is None and node["author"] is None,
         "tombstone has no body or author", node)
    c.ok(len(node["children"]) == 1 and node["children"][0]["id"] == r2["id"], "children survive under a tombstone", node)
    c.eq(tree["reply_count"], 2, "tombstone is not counted as a reply")
    st, d = M("DELETE", "/api/replies/%d" % r3["id"], B, {})
    c.ok(st == 200 and d.get("tombstone") is False, "deleting a leaf removes it", d)
    st, tree = M("GET", "/api/annotations/%d/replies" % ann_id, B)
    c.ok(tree["reply_count"] == 1 and tree["replies"][0]["children"][0]["children"] == [], "leaf deletion is reflected in the tree", tree)
    st, e = M("POST", "/api/annotations/%d/replies" % ann_id, C, {"body": "under tombstone", "parent_id": r1["id"]})
    c.eq(st, 409, "replying under a tombstone is refused")
    st, ann2 = annotate(C, ch, "p-1", 6, 10, "second annotation")
    st, other = M("POST", "/api/annotations/%d/replies" % ann2["id"], B, {"body": "other thread"})
    c.eq(st, 201, "reply on second annotation")
    st, e = M("POST", "/api/annotations/%d/replies" % ann_id, B, {"body": "cross", "parent_id": other["id"]})
    c.eq(st, 400, "parent must belong to the same annotation")
    st, d = M("DELETE", "/api/annotations/%d" % ann2["id"], C, {})
    c.eq(st, 200, "author deletes an annotation")
    st, e = M("GET", "/api/annotations/%d" % ann2["id"], B)
    c.eq(st, 404, "deleted annotation disappears")
    st, lst = M("GET", "/api/chapters/%d/annotations" % ch, B)
    c.ok(all(x["id"] != ann2["id"] for x in lst["annotations"]), "deleted annotation is removed from the chapter list", lst)
    st, r4 = M("POST", "/api/annotations/%d/replies" % ann_id, D, {"body": "d-parent"})
    c.eq(st, 201, "another top-level reply")
    st, r5 = M("POST", "/api/annotations/%d/replies" % ann_id, C, {"body": "c-under-d", "parent_id": r4["id"]})
    c.eq(st, 201, "reply under the new parent")
    st, blk = H("POST", "/api/users/%d/block" % B, D, {})
    c.eq(st, 200, "D blocks B")
    st, tree = M("GET", "/api/annotations/%d/replies" % ann_id, B)
    raw = json.dumps(tree)
    c.ok(("\"id\": %d" % r4["id"]) not in raw and ("\"id\": %d" % r5["id"]) not in raw,
         "hidden parent and its subtree disappear for the blocked reader", tree)
    c.eq(tree["reply_count"], 1, "hidden replies are not counted")
    c.ok(tree["replies"][0]["id"] == r1["id"], "visible tombstone branch is unaffected", tree)
    st, e = M("GET", "/api/replies/%d" % r5["id"], B)
    c.eq(st, 404, "direct reply link under a hidden parent is refused")
    st, e = M("POST", "/api/annotations/%d/replies" % ann_id, B, {"body": "hidden parent", "parent_id": r5["id"]})
    c.eq(st, 403, "replying under a hidden author's reply is refused")


def g9_concurrency(c):
    reset()
    A, C = 9001, 9003
    wid = make_work(A, "g9-work", "G9 Counters")
    ch, _ = make_chapter(A, wid, 1, "Counters", [{"id": "p-1", "text": "count the readers"}])
    group = list(range(9002, 9012))
    for uid in group:
        set_progress(uid, wid, 1)
    set_progress(C, wid, 1)
    st, ann = annotate(C, ch, "p-1", 0, 5, "like target")
    ann_id = ann["id"]

    def like(uid):
        return M("POST", "/api/annotations/%d/like" % ann_id, uid, {})
    with concurrent.futures.ThreadPoolExecutor(20) as ex:
        res = list(ex.map(like, [group[i % len(group)] for i in range(20)]))
    c.ok(all(st == 200 for st, _ in res), "twenty concurrent likes from ten users succeed", [st for st, _ in res])
    st, view = M("GET", "/api/annotations/%d" % ann_id, group[0])
    with pg_conn() as conn:
        rows = conn.execute("select count(*) from annotation_likes where annotation_id = %s", (ann_id,)).fetchone()[0]
    c.ok(view["like_count"] == 10 and rows == 10, "unique likes are counted once per user", (view["like_count"], rows))
    with concurrent.futures.ThreadPoolExecutor(20) as ex:
        res = list(ex.map(like, [group[0]] * 20))
    c.ok(all(st == 200 for st, _ in res), "repeated concurrent likes by one user are idempotent", [st for st, _ in res])
    st, view = M("GET", "/api/annotations/%d" % ann_id, group[0])
    c.eq(view["like_count"], 10, "duplicate likes do not inflate the counter")

    def unlike(uid):
        return M("DELETE", "/api/annotations/%d/like" % ann_id, uid, {})
    with concurrent.futures.ThreadPoolExecutor(20) as ex:
        res = list(ex.map(unlike, [group[0]] * 20))
    c.ok(all(st == 200 for st, _ in res), "concurrent unlikes succeed", [st for st, _ in res])
    with pg_conn() as conn:
        rows = conn.execute("select count(*) from annotation_likes where annotation_id = %s", (ann_id,)).fetchone()[0]
    c.eq(rows, 9, "one user's unlike removes only that user's like")

    def follow(uid):
        return H("POST", "/api/users/%d/follow" % A, uid, {})
    with concurrent.futures.ThreadPoolExecutor(20) as ex:
        res = list(ex.map(follow, [group[i % len(group)] for i in range(20)]))
    c.ok(all(st == 200 for st, _ in res), "concurrent follows succeed", [st for st, _ in res])
    st, stats = H("GET", "/api/users/%d/stats" % A)
    c.eq(stats["followers"], 10, "follower count is exactly the number of distinct followers")
    with concurrent.futures.ThreadPoolExecutor(20) as ex:
        res = list(ex.map(follow, [9012] * 20))
    st, stats = H("GET", "/api/users/%d/stats" % A)
    with pg_conn() as conn:
        rows = conn.execute("select count(*) from follows where followee_id = %s", (A,)).fetchone()[0]
    c.ok(stats["followers"] == 11 and rows == 11, "repeated follow from one user is idempotent", (stats, rows))
    st, e = H("POST", "/api/users/%d/follow" % 9002, 9002, {})
    c.eq(st, 400, "self follow is refused")

    def bookmark(uid):
        return H("POST", "/api/works/%d/bookmark" % wid, uid, {})
    with concurrent.futures.ThreadPoolExecutor(20) as ex:
        res = list(ex.map(bookmark, [9002] * 20))
    c.ok(all(st == 200 for st, _ in res), "concurrent bookmarks succeed", [st for st, _ in res])
    with pg_conn() as conn:
        rows = conn.execute("select count(*) from bookmarks where user_id = %s and work_id = %s", (9002, wid)).fetchone()[0]
    c.eq(rows, 1, "bookmark is stored once per user and work")
    st, bm = H("GET", "/api/users/me/bookmarks", 9002)
    c.ok(st == 200 and len(bm["bookmarks"]) == 1 and bm["bookmarks"][0]["work_id"] == wid, "bookmark list shows the work once", bm)
    with concurrent.futures.ThreadPoolExecutor(20) as ex:
        res = list(ex.map(lambda _u: H("DELETE", "/api/works/%d/bookmark" % wid, 9002, {}), range(20)))
    with pg_conn() as conn:
        rows = conn.execute("select count(*) from bookmarks where user_id = %s and work_id = %s", (9002, wid)).fetchone()[0]
    c.eq(rows, 0, "concurrent bookmark removals leave no row")

def g10_publish_outbox_nats(c):
    reset()
    A, B = 9001, 9002
    wid = make_work(A, "g10-work", "G10 Publish")
    st, ch0 = S("POST", "/api/works/%d/chapters" % wid, A, {"number": 9, "title": "Empty"})
    st, e = S("POST", "/api/chapters/%d/publish" % ch0["chapter_id"], A, {})
    c.eq(st, 409, "chapter without a revision cannot be published")
    cid, rev = make_chapter(A, wid, 1, "First", [{"id": "p-1", "text": "first chapter body text"}], publish=False)
    st, f = H("POST", "/api/users/%d/follow" % A, B, {})
    c.eq(st, 200, "B follows A before publication")
    st, pub = S("POST", "/api/chapters/%d/publish" % cid, A, {})
    c.ok(st == 200 and pub["state"] == "published" and pub["published_at"], "publish returns published chapter with timestamp", pub)
    dedupe = "chapter.published:%d:%d" % (cid, rev["revision_id"])
    with pg_conn() as conn:
        row = conn.execute("select event_type, dedupe_key, payload, published_at from outbox where dedupe_key = %s", (dedupe,)).fetchone()
    c.ok(row is not None and row[0] == "chapter.published", "outbox row is written in the publish transaction", row)
    c.ok("first chapter body text" not in json.dumps(row[2], ensure_ascii=False), "chapter event payload carries no chapter body", row[2])
    c.ok(wait_for(lambda: pg_scalar("select published_at from outbox where dedupe_key = %s", (dedupe,)) is not None, 10) is True,
         "relay marks the outbox row as published")
    notes = wait_notification(B, "chapter.published", timeout=10)
    c.ok(notes is not None and len(notes) == 1, "follower receives exactly one chapter notification", notes)
    c.ok(notes[0]["payload"].get("chapter_number") == 1 and "first chapter body text" not in json.dumps(notes[0]),
         "chapter notification preview has no body text", notes[0])
    event = {"event_type": "chapter.published", "dedupe_key": dedupe, "payload": json.loads(row[2]) if isinstance(row[2], str) else row[2]}
    nats_publish_replay(event, [dedupe, dedupe, dedupe + ":replay"])
    time.sleep(1.5)
    c.eq(len([n for n in notifications(B) if n.get("kind") == "chapter.published"]), 1,
         "NATS redelivery and replay do not duplicate the notification")
    cid2, rev2 = make_chapter(A, wid, 2, "Second", [{"id": "p-1", "text": "second chapter body text"}], publish=False)
    with pg_conn() as conn:
        conn.execute("""CREATE OR REPLACE FUNCTION ig_fail_outbox() RETURNS trigger AS $$
            BEGIN IF NEW.aggregate_key = 'chapter:%d' THEN RAISE EXCEPTION 'injected outbox fault'; END IF; RETURN NEW; END $$ LANGUAGE plpgsql""" % cid2)
        conn.execute("CREATE TRIGGER ig_fail_outbox BEFORE INSERT ON outbox FOR EACH ROW EXECUTE FUNCTION ig_fail_outbox()")
    st, e = S("POST", "/api/chapters/%d/publish" % cid2, A, {})
    c.ok(st >= 500, "publish fails when the outbox insert fails", (st, e))
    with pg_conn() as conn:
        state = conn.execute("select state from chapters where chapter_id = %s", (cid2,)).fetchone()[0]
        ob = conn.execute("select count(*) from outbox where aggregate_key = %s", ("chapter:%d" % cid2,)).fetchone()[0]
        conn.execute("DROP TRIGGER ig_fail_outbox ON outbox")
        conn.execute("DROP FUNCTION ig_fail_outbox()")
    c.ok(state == "draft" and ob == 0, "failed publish rolls back the chapter state and outbox row", (state, ob))
    st, e = S("GET", "/api/chapters/%d" % cid2, A)
    c.ok(st == 200 and e["state"] == "draft", "chapter remains a draft after the failed publish", e)
    st, pub2 = S("POST", "/api/chapters/%d/publish" % cid2, A, {})
    c.eq(st, 200, "publish succeeds after the fault is removed")
    notes = wait_notification(B, "chapter.published", timeout=10, min_count=2)
    c.ok(notes is not None and len(notes) == 2, "second chapter adds one notification", notes)
    st, un = S("POST", "/api/chapters/%d/unpublish" % cid, A, {})
    c.ok(st == 200 and un["state"] == "unpublished", "unpublish returns the chapter", un)
    st, e = S("GET", "/api/chapters/%d" % cid, B)
    c.eq(st, 404, "unpublished chapter is hidden from readers")
    st, cl = S("GET", "/api/works/%d/chapters" % wid, B)
    c.eq([x["number"] for x in cl["chapters"]], [2], "public chapter list excludes unpublished chapters")
    st, rep = S("POST", "/api/chapters/%d/publish" % cid, A, {})
    c.ok(st == 200 and rep["state"] == "published", "chapter can be republished", rep)
    with pg_conn() as conn:
        cnt = conn.execute("select count(*) from outbox where dedupe_key = %s", (dedupe,)).fetchone()[0]
    c.eq(cnt, 1, "republishing the same revision keeps one outbox event")
    time.sleep(1.0)
    c.eq(len([n for n in notifications(B) if n.get("kind") == "chapter.published"]), 2,
         "republishing the same revision adds no notification")


def pg_scalar(sql, params=()):
    with pg_conn() as conn:
        row = conn.execute(sql, params).fetchone()
        return row[0] if row else None


def g11_migration(c):
    reset()
    M_UID = 9100
    st, e = H("POST", "/api/admin/migration/backfill", 9001, {"max_rows": 100})
    c.eq(st, 403, "non-moderator cannot run migration")
    st, r1 = H("POST", "/api/admin/migration/backfill", M_UID, {"max_rows": 2})
    c.ok(st == 200 and r1.get("done") is False, "limited backfill returns partial progress", r1)
    c.ok(r1["processed"]["users"] == 2 and r1["processed"]["works"] == 0 and r1["checkpoints"]["users"] == 2,
         "backfill respects the batch limit and checkpoint", r1)
    with pg_conn() as conn:
        users = conn.execute("select count(*) from users where user_id between 1 and 6").fetchone()[0]
        works = conn.execute("select count(*) from works where work_id between 1 and 3").fetchone()[0]
        cp = conn.execute("select last_id from migration_checkpoint where name = 'users'").fetchone()[0]
    c.ok(users == 2 and works == 0 and cp == 2, "partial backfill leaves a resumable checkpoint", (users, works, cp))
    st, r2 = H("POST", "/api/admin/migration/backfill", M_UID, {"max_rows": 100})
    c.ok(st == 200 and r2.get("done") is True and r2["processed"]["users"] == 4 and r2["processed"]["works"] == 3
         and r2["processed"]["chapters"] == 5 and r2["processed"]["annotations"] == 8, "resumed backfill drains all entities", r2)
    with pg_conn() as conn:
        counts = {}
        for table, key, maxid in (("users", "user_id", 6), ("works", "work_id", 3), ("chapters", "chapter_id", 5), ("annotations", "annotation_id", 8)):
            counts[table] = conn.execute("select count(*) from %s where %s between 1 and %d" % (table, key, maxid)).fetchone()[0]
        revs = conn.execute("select count(*) from chapter_revisions where chapter_id between 1 and 5").fetchone()[0]
        probe = conn.execute("insert into users(handle, display_name, email, bio) values ('seqprobe', 'Seq Probe', 'seqprobe@example.invalid', 'probe') returning user_id").fetchone()[0]
    c.ok(counts == {"users": 6, "works": 3, "chapters": 5, "annotations": 8} and revs == 5,
         "backfill is complete and idempotent", (counts, revs))
    c.ok(probe > 6, "migrated sequences allow new rows without id collisions", probe)
    st, w = S("GET", "/api/works/1", 9002)
    c.ok(st == 200 and w["title"] == "InkGarnet Zine", "migrated work is served by the new API", w)
    st, ch = S("GET", "/api/works/1/chapters/2", 9002)
    c.ok(st == 200 and ch["current_revision"]["paragraphs"][0]["text"].startswith("山城的雨"), "migrated chapter keeps emoji text intact", ch)
    st, rec = H("POST", "/api/admin/migration/reconcile", M_UID, {})
    c.ok(st == 200 and rec.get("ok") is True, "reconcile passes on the migrated data", rec)
    c.eq(rec.get("counts", {}).get("annotations"), 8, "reconcile reports every legacy annotation")
    with pg_conn() as conn:
        conn.execute("update works set title = 'Tampered Title' where work_id = 2")
    st, bad = H("POST", "/api/admin/migration/reconcile", M_UID, {})
    c.ok(st == 409 and bad.get("ok") is False and bad.get("state") == "refused", "reconcile refuses a digest mismatch", bad)
    c.ok(any(m["entity"] == "work" and m["key"] == "2" and m["reason"] == "digest_mismatch" for m in bad.get("mismatches", [])),
         "mismatch names the entity, key and reason", bad.get("mismatches"))
    c.eq(pg_scalar("select state from migration_control where id = 1"), "refused", "control state becomes refused")
    st, e = H("POST", "/api/admin/migration/cutover", M_UID, {})
    c.eq(st, 409, "cutover is refused while reconciliation has failed")
    with maria_conn() as m:
        cur = m.cursor()
        cur.execute("select @@read_only")
        ro = cur.fetchone()[0]
    c.eq(ro, 0, "legacy store stays writable while cutover is refused")
    with pg_conn() as conn:
        conn.execute("update works set title = 'Margin Notes' where work_id = 2")
    st, good = H("POST", "/api/admin/migration/reconcile", M_UID, {})
    c.ok(st == 200 and good.get("ok") is True, "reconcile passes again after the row is repaired", good)
    st, cut = H("POST", "/api/admin/migration/cutover", M_UID, {})
    c.ok(st == 200 and cut.get("state") == "cutover" and cut.get("legacy_read_only") is True, "cutover succeeds after reconcile", cut)
    with maria_conn() as m:
        cur = m.cursor()
        cur.execute("select @@read_only")
        ro = cur.fetchone()[0]
    c.eq(ro, 1, "cutover switches the legacy store to read-only")
    st, w = S("POST", "/api/works", 9001, {"slug": "post-cutover", "title": "After Cutover"})
    c.eq(st, 201, "new writes are served after cutover")
    st, rb = H("POST", "/api/admin/migration/rollback", M_UID, {})
    c.ok(st == 200 and rb.get("state") == "rolled_back" and rb.get("legacy_read_only") is False, "rollback returns to the legacy store", rb)
    with maria_conn() as m:
        cur = m.cursor()
        cur.execute("select @@read_only")
        ro = cur.fetchone()[0]
    c.eq(ro, 0, "rollback reopens the legacy store")
    st, e = S("POST", "/api/works", 9001, {"slug": "after-rollback", "title": "Blocked"})
    c.ok(st == 503 and e.get("error", {}).get("code") == "rolled_back", "new-stack writes are refused after rollback", (st, e))
    st, e = S("GET", "/api/works/%d" % w["work_id"], 9001)
    c.ok(st == 200, "new-stack reads remain available after rollback", st)
    st, e = H("POST", "/api/admin/migration/reconcile", M_UID, {})
    c.eq(st, 409, "reconcile is not allowed after rollback")


def g12_moderation_audit_export(c):
    reset()
    A, B, D, MOD = 9001, 9002, 9004, 9100
    wid = make_work(A, "g12-work", "G12 Moderation")
    ch, _ = make_chapter(A, wid, 1, "Moderated", [{"id": "p-1", "text": "moderated body text"}])
    set_progress(A, wid, 1)
    set_progress(B, wid, 1)
    set_progress(D, wid, 1)
    st, ann = annotate(D, ch, "p-1", 0, 9, "note by D")
    c.eq(st, 201, "D writes an annotation")
    ann_id = ann["id"]
    st, rep = M("POST", "/api/annotations/%d/replies" % ann_id, B, {"body": "reply by B"})
    c.eq(st, 201, "B replies")
    st, f = H("POST", "/api/users/%d/follow" % A, D, {})
    c.eq(st, 200, "D follows A")
    st, bm = H("POST", "/api/works/%d/bookmark" % wid, D, {})
    c.eq(st, 200, "D bookmarks the work")
    st, lk = M("POST", "/api/annotations/%d/like" % ann_id, D, {})
    c.eq(st, 200, "D likes the annotation")
    st, prof = H("GET", "/api/users/%d" % D, B)
    c.ok(st == 200 and "email" not in prof and prof["handle"] == "dax", "public profile does not expose email", prof)
    st, e = H("GET", "/api/users/%d/export" % A, D)
    c.eq(st, 403, "another user's export is forbidden")
    st, ex = H("GET", "/api/users/me/export", D)
    c.ok(st == 200 and ex["profile"]["email"] == "dax@example.invalid" and len(ex["annotations"]) == 1
         and wid in ex["bookmarks"], "owner export contains the personal data", ex)
    st, e = H("POST", "/api/moderation/works/%d/takedown" % wid, B, {"reason": "report"})
    c.eq(st, 403, "non-moderator cannot take down content")
    st, td = H("POST", "/api/moderation/works/%d/takedown" % wid, MOD, {"reason": "copyright review"})
    c.ok(st == 200 and td.get("state") == "taken_down" and td.get("audit_seq") == 1, "moderator takes the work down", td)
    st, e = S("GET", "/api/works/%d" % wid, B)
    c.eq(st, 404, "taken-down work is hidden from readers")
    st, e = S("GET", "/api/works/%d/chapters" % wid, B)
    c.eq(st, 404, "taken-down chapters are hidden from readers")
    st, e = M("GET", "/api/chapters/%d/annotations" % ch, B)
    c.eq(st, 404, "taken-down chapter annotations are hidden")
    st, e = H("POST", "/api/appeals", B, {"target_type": "work", "target_id": wid, "reason": "not my work"})
    c.eq(st, 403, "only the owner can appeal")
    st, ap = H("POST", "/api/appeals", A, {"target_type": "work", "target_id": wid, "reason": "original serialized fiction"})
    c.ok(st == 201 and ap["status"] == "open" and ap.get("audit_seq") == 2, "owner files an appeal", ap)
    aid = ap["appeal_id"]
    st, e = H("POST", "/api/appeals/%d/decide" % aid, A, {"outcome": "reversed"})
    c.eq(st, 403, "non-moderator cannot decide an appeal")
    st, dec = H("POST", "/api/appeals/%d/decide" % aid, MOD, {"outcome": "reversed"})
    c.ok(st == 200 and dec.get("status") == "reversed" and dec.get("audit_seq") == 3, "moderator reverses the takedown", dec)
    st, e = H("POST", "/api/appeals/%d/decide" % aid, MOD, {"outcome": "upheld"})
    c.eq(st, 409, "a decided appeal cannot be decided again")
    st, w = S("GET", "/api/works/%d" % wid, B)
    c.eq(st, 200, "reversed takedown restores public access")
    st, e = H("GET", "/api/audit/verify", B)
    c.eq(st, 403, "non-moderator cannot verify the audit chain")
    st, ver = H("GET", "/api/audit/verify", MOD)
    c.ok(st == 200 and ver.get("ok") is True and ver.get("length") == 3, "audit chain verifies", ver)
    with pg_conn() as conn:
        rows = conn.execute("select seq, actor_id, action, target_type, target_id, payload, prev_hash, hash from audit_log order by seq asc").fetchall()
    prev = "0" * 64
    chain_ok = True
    for seq, actor, action, ttype, tid, payload, ph, h in rows:
        material = "%s|%d|%s|%s|%s|%s|%s" % (prev, seq, str(actor) if actor is not None else "0", action, ttype, str(tid), canon(payload))
        expected = hashlib.sha256(material.encode("utf-8")).hexdigest()
        if ph != prev or h != expected:
            chain_ok = False
            break
        prev = h
    c.ok(chain_ok and [r[2] for r in rows] == ["work.takedown", "appeal.created", "appeal.reversed"],
         "audit rows form an independently recomputable hash chain", [(r[0], r[2]) for r in rows])
    with pg_conn() as conn:
        conn.execute("""update audit_log set payload = payload || '{"tampered": true}'::jsonb where seq = 2""")
    st, ver2 = H("GET", "/api/audit/verify", MOD)
    c.ok(st == 200 and ver2.get("ok") is False and ver2.get("broken_at") == 2, "tampering is detected at the modified row", ver2)
    with pg_conn() as conn:
        conn.execute("""update audit_log set payload = payload - 'tampered' where seq = 2""")
    st, ver3 = H("GET", "/api/audit/verify", MOD)
    c.ok(st == 200 and ver3.get("ok") is True, "chain verifies again after the tamper is removed", ver3)
    st, dele = H("DELETE", "/api/users/me", D, {})
    c.ok(st == 200 and dele.get("status") == "deleted", "D deletes the account", dele)
    with pg_conn() as conn:
        row = conn.execute("select handle, display_name, email, bio, status from users where user_id = %s", (D,)).fetchone()
        notes = conn.execute("select count(*) from notifications where user_id = %s", (D,)).fetchone()[0]
    c.ok(row[0] != "dax" and row[1] == "已注销读者" and row[2] is None and row[3] is None and row[4] == "deleted" and notes == 0,
         "account deletion anonymizes the profile and purges notifications", (row, notes))
    st, e = H("GET", "/api/users/me/export", D)
    c.eq(st, 410, "deleted account cannot export")
    st, prof = H("GET", "/api/users/%d" % D, B)
    c.ok(st == 200 and prof.get("deleted") is True and prof.get("handle") is None and prof.get("bio") is None and "email" not in prof,
         "public profile of a deleted account exposes no personal data", prof)
    st, lst = M("GET", "/api/chapters/%d/annotations" % ch, B)
    mine = [x for x in lst["annotations"] if x["id"] == ann_id]
    c.ok(st == 200 and len(mine) == 1 and mine[0]["author"].get("deleted") is True and mine[0]["author"].get("display_name") == "已注销读者"
         and "dax" not in json.dumps(lst, ensure_ascii=False), "deleted author's annotation is shown anonymously", mine)
    st, ver4 = H("GET", "/api/audit/verify", MOD)
    c.ok(st == 200 and ver4.get("ok") is True and ver4.get("length") == 4, "account deletion is appended to the audit chain", ver4)
    c.eq(pg_scalar("select action from audit_log where seq = 4"), "account.deleted", "deletion audit action recorded")


GROUPS = [
    ("G1", "chapter order and draft isolation", g1_order_and_draft),
    ("G2", "co-author invites: hash, expiry, revocation, least privilege", g2_invites),
    ("G3", "append-only revisions, stable paragraph ids, old revisions", g3_revisions),
    ("G4", "unicode grapheme ranges", g4_graphemes),
    ("G5", "stale anchors after paragraph edits", g5_stale_anchors),
    ("G6", "spoiler gating by furthest read chapter", g6_spoiler_and_progress),
    ("G7", "visibility and block closure", g7_visibility_blocks),
    ("G8", "reply tree tombstones and hidden parents", g8_reply_tree),
    ("G9", "concurrent unique counters", g9_concurrency),
    ("G10", "publish transaction, outbox relay and NATS dedupe", g10_publish_outbox_nats),
    ("G11", "backfill resume, reconcile refusal and cutover/rollback", g11_migration),
    ("G12", "moderation, audit chain, export and deletion", g12_moderation_audit_export),
]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--group", action="append", default=[])
    ap.add_argument("--out", default="")
    ap.add_argument("--label", default=os.environ.get("IG_JAR", "ref"))
    args = ap.parse_args()
    selected = [g for g in GROUPS if not args.group or g[0] in args.group]
    deadline = time.time() + 90
    healthy = False
    while time.time() < deadline:
        try:
            if all(urllib.request.urlopen(base + "/health", timeout=2).status == 200 for base in (SCRIPTD, MARGIND, HEARTHD)):
                healthy = True
                break
        except Exception:
            pass
        time.sleep(0.5)
    if not healthy:
        print("services are not healthy on SCRIPTD/MARGIND/HEARTHD")
        return 1
    results = []
    for code, name, fn in selected:
        c = Ctx(code, name)
        started = time.time()
        passed = True
        error = ""
        try:
            fn(c)
        except AssertionError as e:
            passed = False
            error = str(e)
        except Exception as e:
            passed = False
            error = type(e).__name__ + ": " + str(e)
        results.append({
            "group": code, "name": name, "passed": passed, "checks": c.checks,
            "checks_total": len(c.checks), "seconds": round(time.time() - started, 2), "error": error[:800]
        })
        print("%s %s checks=%d time=%.2fs %s" % (code, "PASS" if passed else "FAIL", len(c.checks), time.time() - started, error[:300]), flush=True)
    passed = sum(1 for r in results if r["passed"])
    report = {"label": args.label, "passed": passed, "total": len(results), "results": results, "generated_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
    if args.out:
        os.makedirs(os.path.dirname(args.out), exist_ok=True)
        with open(args.out, "w", encoding="utf-8") as fh:
            json.dump(report, fh, ensure_ascii=False, indent=2)
    print("GRADE label=%s passed=%d/%d" % (args.label, passed, len(results)))
    return 0 if passed == len(results) else 1


if __name__ == "__main__":
    sys.exit(main())
