# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Hostile input for EVERY route of ``/api`` and ``/rest``, taken from the app's
own ``url_map``: a new route is covered by being one.

What a route reads is asked of the route: the request's arguments and its JSON
body say which keys were looked up, a first value that gets further than the
others is kept for each (``Route.learn``), and then every key is given what no
client sends while the others stay plausible. An answer is a 500 when the server
said so or let an exception out; 502 to 504 are a source or a tool away.
"""

import io
import json
import os
import random
import re
import shutil
import socket
import tempfile
import time
import wave
from contextlib import ExitStack
from unittest import mock
from urllib.parse import quote

from peewee import OperationalError
from flask import Request, has_request_context
from werkzeug.datastructures import ImmutableMultiDict

from neezer import db as D
from neezer.config import DefaultConfig
from neezer.managers.user import UserManager
from neezer.web import create_application

PASSWORD = "Zorglub-77q"
HUGE = 10**400
#: What a JSON body may hold and no route expects.
BODY = [
    None, True, 0, -1, 1.5, 2**31, 2**63, HUGE, -HUGE, float("inf"), float("nan"), 1e308,
    "", "x" * 5000, "a\0b", "a\ud800", "٣", "9" * 400, "../../x", "%", "' OR 1=1 --",
    [], {}, [[]], [None, 1, "x"], [{}], {"a": {"b": []}}, ["a\0b"], ["a\ud800"], [HUGE],
]
#: The same for an address: already encoded.
TEXT = [
    "", "0", "-1", "1.5", "nan", "inf", "1e999", "9" * 400, str(2**31), str(2**63), "true", "x" * 3000,
    "%00", "a%00b", "%ED%A0%80", "%FF", "%F0%9F%98%80", "%D9%A3", "..%2F..%2Fx", "%25", "%27", "%7B%7D", "%0D%0Ax",
    "00000000-0000-0000-0000-000000000000",
]
RAW = [b"", b"[]", b"[1]", b"1", b'"x"', b"null", b"{", b"\xff\xfe", b'{"a":' * 3000, b"[" * 200000]
#: What every route reads before its own work, tried on one of them.
COMMON = {"bg", "f", "callback", "u", "p", "c", "v", "t", "s"}
HOST = "GET /rest/getUser"
_WORD = re.compile(r"\A[A-Za-z][\w.:-]{0,24}\Z")


class Seen(dict):
    """A parsed JSON object that says which of its keys were asked for."""

    def __init__(self, value, path, asked):
        super().__init__((k, watched(v, (*path, k), asked)) for k, v in value.items())
        self._path, self._asked = path, asked

    def _note(self, key):
        if isinstance(key, str):
            self._asked.setdefault((*self._path, key), None)

    def get(self, key, default=None):
        self._note(key)
        return super().get(key, default)

    def __getitem__(self, key):
        self._note(key)
        return super().__getitem__(key)

    def __contains__(self, key):
        self._note(key)
        return super().__contains__(key)


def watched(value, path, asked):
    if isinstance(value, dict):
        return Seen(value, path, asked)
    if isinstance(value, list):
        return [watched(v, (*path, "*"), asked) for v in value]
    return value


class Endless(io.RawIOBase):
    """A chunked body: no length said, 32 MB if somebody reads them."""

    SIZE = 32 * 1024 * 1024

    def __init__(self):
        super().__init__()
        self.taken = 0

    def readable(self):
        return True

    def tell(self):  # the test client measures what it sends
        return 0

    def seek(self, *_args):
        return 0

    def readinto(self, b):
        n = min(len(b), self.SIZE - self.taken)
        b[:n] = b" " * n
        self.taken += n
        return n


def _put(body, path, value):
    """``value`` at ``path`` of ``body``, ``*`` being the one row of a list."""
    here = body
    for step, following in zip(path[:-1], path[1:]):
        fresh = [{}] if following == "*" else {}
        if step == "*":
            step = 0
        try:
            if not isinstance(here[step], type(fresh)) or not here[step]:
                here[step] = fresh
        except (KeyError, IndexError, TypeError):
            here[step] = fresh
        here = here[step]
    here[0 if path[-1] == "*" else path[-1]] = value


class Route:
    def __init__(self, bench, rule, method):
        self.bench, self.rule, self.method = bench, rule, method
        self.url = {}  # argument of the path -> a value, encoded
        self.args = {}  # argument of the query -> a value, encoded
        self.body = {}  # path in the JSON body -> a value
        self.auth = {"u": "alice", "p": PASSWORD, "c": "x", "v": "1.12.0"} if rule.rule.startswith("/rest/") else {}
        view = bench.app.view_functions[rule.endpoint]
        self.words = _words(view)

    @property
    def name(self):
        return f"{self.method} {self.rule.rule}"

    def send(self, client, url=None, args=None, body=None, **kw):
        path = re.sub(
            r"<(?:[^<>:]+(?:\([^)]*\))?:)?([^<>]+)>",
            lambda m: (url or {}).get(m.group(1), self.url.get(m.group(1), "1")),
            self.rule.rule,
        )
        query = {**{k: quote(v) for k, v in self.auth.items()}, **self.args, **(args or {})}
        query = {k: v for k, v in query.items() if v is not None}
        path += "?" + "&".join(f"{quote(k)}={v}" for k, v in query.items())
        if self.method != "GET" and not kw:
            sent, given = {}, {k: v for k, v in self.body.items() if v is not None} | (body or {})
            for place, value in sorted(given.items(), key=lambda p: (len(p[0]), str(p[0]))):
                _put(sent, place, value)
            kw = {"data": json.dumps(sent), "content_type": "application/json"}
        return self.bench.ask(client, path, self.method, **kw)

    def _try(self, **kw):
        """How far a request gets: more is further. Notes what it asked for."""
        bench = self.bench
        before = len(bench.args) + len(bench.keys)
        status = self.send(bench.alice, **kw)
        bench.restore(self.method)
        return status < 400, status != 404, status != 400, len(bench.args) + len(bench.keys) - before

    def _keep(self, kind, key, candidates):
        """The first value that gets further than none at all, None without one."""
        best, kept = self._try() if kind != "url" else (False,), None
        for value in candidates:
            score = self._try(**{kind: {key: value}})
            if score > best:
                best, kept = score, value
            if kind == "url" and score[0]:
                break
        getattr(self, kind)[key] = kept if kept is not None or kind != "url" else "1"

    def _ids(self, key):
        return self.bench.ids if key.lower().endswith("id") else self.bench.ids[:1]

    def learn(self):
        """Fills in what the route reads, with values that get somewhere."""
        bench = self.bench
        bench.args, bench.keys = {}, {}
        for arg in self.rule.arguments:
            self._keep("url", arg, [*bench.ids, "1", "alice", "track", "deezer"])
        self.send(bench.alice)
        bench.restore(self.method)
        done = set()
        for _ in range(4):
            todo = [("args", k) for k in bench.args if self.name == HOST or k not in COMMON]
            todo += [("body", k) for k in bench.keys if len(k) <= 5]
            todo = [t for t in todo if t not in done]
            if not todo:
                break
            for kind, key in todo:
                done.add((kind, key))
                if kind == "args":
                    values = [*self._ids(key), "1", "x", *map(quote, self.words)]
                else:
                    values = [*self._ids(key[-1]), 1, True, "x", [bench.ids[0]], [{}], {}, *self.words]
                self._keep(kind, key, values)

    def attack(self, pick=None):
        """Each key in turn. ``pick(values)`` draws among them, all without it."""
        pick = pick or (lambda values: values)
        client = self.bench.alice
        for arg in self.rule.arguments:
            for value in pick(TEXT):
                self._judge(client, f"{arg}={value[:24]}", url={arg: value})
        for key in list(self.args):
            for value in pick(TEXT):
                self._judge(client, f"?{key}={value[:24]}", args={key: value})
        for key in list(self.body):
            for value in pick(BODY):
                self._judge(client, f"{'.'.join(key)}={ascii(value)[:24]}", body={key: value})
        if self.method != "GET":
            for raw in pick(RAW):
                self._judge(client, f"body {raw[:12]}", data=raw, content_type="application/json")
        for name in ("bob", "anonymous"):
            self._judge(getattr(self.bench, name), name)

    def _judge(self, client, what, **kw):
        status = self.send(client, **kw)
        if status == 500:
            self.bench.bad.setdefault(self.name, []).append((what, self.bench.why))
        self.bench.restore(self.method)

    def drink(self, client):
        """The bytes read from a body that says no length."""
        body = Endless()
        self.send(
            client, input_stream=body, content_type="application/json",
            environ_overrides={"HTTP_TRANSFER_ENCODING": "chunked", "wsgi.input_terminated": True},
        )
        self.bench.restore(self.method)
        return body.taken


def _words(view):
    """The words a view compares with: its enumerations are among them."""
    while hasattr(view, "__wrapped__"):
        view = view.__wrapped__
    found = []

    def walk(consts):
        for c in consts:
            if isinstance(c, (tuple, frozenset)):
                walk(sorted(c, key=str))
            elif isinstance(c, str) and _WORD.match(c) and c not in found:
                found.append(c)

    walk(view.__code__.co_consts)
    return found[:8]


class Bench:
    """The app on ``uri`` (a SQLite file when None), offline, with one of each
    thing in it, put back after every request that may have changed something."""

    #: Leaving, and what answers without end by design.
    SKIP = re.compile(r"logout|static")

    def __init__(self, uri=None):
        self.dir = tempfile.mkdtemp()
        folder, self.bad, self.args, self.keys, self.why = self.dir, {}, {}, {}, ""
        self.count = 0
        uri = uri or f"sqlite:///{folder}/db"
        self.patches = ExitStack()

        class Config(DefaultConfig):
            TESTING = True

            def __init__(self):
                super().__init__()
                self.BASE = dict(self.BASE, database_uri=uri)
                self.WEBAPP = dict(self.WEBAPP, cache_dir=folder, mount_webui=True, mount_api=True)
                self.DEEZER = dict(self.DEEZER, archive_dir=folder + "/archive")

        self._patch()
        self.app = create_application(Config())
        self.app.logger.disabled = True
        self._seed()
        self._save()

    # -- the world ----------------------------------------------------------------

    def _patch(self):
        bench = self
        resolve = socket.getaddrinfo

        def nowhere(host, *a, **k):
            if host not in ("127.0.0.1", "localhost", "::1", None):
                raise socket.gaierror("offline")
            return resolve(host, *a, **k)

        connect = socket.socket.connect

        def local(sock, address):
            if sock.family in (socket.AF_INET, socket.AF_INET6) and address[0] not in ("127.0.0.1", "::1"):
                raise OSError("offline")
            return connect(sock, address)

        loads = json.loads

        def seen(text, *a, **kw):
            value = loads(text, *a, **kw)
            if has_request_context() and not kw and bench.sent is not None:
                raw = text.encode("utf-8", "surrogatepass") if isinstance(text, str) else bytes(text)
                if raw == bench.sent:
                    return watched(value, (), bench.keys)
            return value

        class Asked(ImmutableMultiDict):
            def get(self, key, *a, **kw):
                bench.args.setdefault(key, None)
                return super().get(key, *a, **kw)

            def getlist(self, key, *a, **kw):
                bench.args.setdefault(key, None)
                return super().getlist(key, *a, **kw)

            def __contains__(self, key):
                bench.args.setdefault(key, None)
                return super().__contains__(key)

            def __getitem__(self, key):
                bench.args.setdefault(key, None)
                return super().__getitem__(key)

        from neezer.ratelimit import RateLimiter, WindowLimiter
        from neezer.webui.playlist_share import _RequestLimiter as First
        from neezer.webui.trackshare import _RequestLimiter as Second

        for target, name, value in (
            (socket, "getaddrinfo", nowhere),
            (socket.socket, "connect", local),
            (json, "loads", seen),
            (Request, "parameter_storage_class", Asked),
            (RateLimiter, "is_blocked", lambda *_a: False),
            (WindowLimiter, "allow", lambda *_a: (True, 0)),
            (First, "allow", lambda *_a: (True, 0)),
            (Second, "allow", lambda *_a: (True, 0)),
        ):
            self.patches.enter_context(mock.patch.object(target, name, value))
        self.sent = None

    def client(self, name):
        client = self.app.test_client()
        if name:
            r = client.post("/api/login", json={"username": name, "password": PASSWORD})
            assert r.status_code == 200, r.get_data()
        return client

    def _seed(self):
        from neezer.deezer import library

        for name in ("alice", "bob"):
            UserManager.add(name, PASSWORD, admin=name == "alice")
        self.alice, self.bob, self.anonymous = self.client("alice"), self.client("bob"), self.client(None)
        alice = D.User.get(name="alice")
        root = library.get_root_folder(self.dir + "/archive")
        tracks = [
            library.upsert_track({
                "SNG_ID": str(900 + i), "SNG_TITLE": f"T{i}", "ART_NAME": "A", "ART_ID": "40",
                "ALB_TITLE": "B", "ALB_ID": "41", "DURATION": "60", "TRACK_NUMBER": str(i), "DISK_NUMBER": "1",
            }, root)
            for i in range(3)
        ]
        t = tracks[0]
        os.makedirs(os.path.dirname(t.path), exist_ok=True)
        with wave.open(t.path, "wb") as fh:  # what ffmpeg reads is the content, not the name
            fh.setparams((1, 2, 8000, 0, "NONE", ""))
            fh.writeframes(b"\0\x10\0\xf0" * 8000)
        t.last_modification = 1
        t.save()
        channel = D.PodcastChannel.create(user=alice, url="https://example.test/feed", title="S")
        episode = D.PodcastEpisode.create(channel=channel, title="E", duration=60, status="completed")
        radio = D.RadioStation.create(name="R", stream_url="https://example.test/r")
        playlist = self.alice.post("/api/playlists", json={"title": "P", "tracks": [str(x.id) for x in tracks]})
        folder = self.alice.post("/api/playlist-folders", json={"name": "D"}).get_json() or {}
        cast = self.alice.post("/api/cast/links", json={}).get_json()
        share = self.alice.post(f"/api/track/{t.id}/share", json={}).get_json()["link"]
        pid = playlist.get_json()["id"]
        shared = self.alice.post(f"/api/playlist/{pid}/share", json={}).get_json()["link"]
        self.alice.post("/api/listen", json={"deezer_id": "900", "listened": 60})
        self.alice.post("/api/favorite", json={"deezer_id": "900", "favorite": True})
        self.alice.post("/api/remote/here", json={"device": "alice-phone-1", "label": "x"})
        self.ids = [str(x) for x in (
            t.id, "900", pid, t.album_id, t.artist_id, episode.id, channel.id, radio.id, "alice-phone-1",
            cast["id"], cast["path"].rsplit("/", 1)[-1], share["token"], shared["token"], alice.id,
            folder.get("id"), t.folder_id,
        ) if x]


    def _save(self):
        """The rows as they are, to be put back."""
        db = D.db
        self.sqlite = "sqlite" in type(db.obj).__name__.lower()
        if self.sqlite:
            import sqlite3

            self.copy = sqlite3.connect(":memory:", check_same_thread=False)
            db.connection().backup(self.copy)
            return
        self.names = [n for n in db.get_tables()]
        db.execute_sql("CREATE SCHEMA hostile_copy")
        for n in self.names:
            db.execute_sql(f'CREATE TABLE hostile_copy."{n}" AS TABLE "{n}"')  # nosec B608
        self.mark = self._written()

    def restore(self, method="POST"):
        if method == "GET":
            return
        db = D.db
        if db.is_closed():
            db.connect()
        if self.sqlite:
            self.copy.backup(db.connection())
            return
        db.rollback()
        if self._written() == self.mark:
            return
        for _ in range(5):
            try:
                with db.atomic():
                    db.execute_sql("SET LOCAL session_replication_role = replica")
                    for n in self.names:
                        db.execute_sql(f'DELETE FROM "{n}"')  # nosec B608
                        db.execute_sql(f'INSERT INTO "{n}" SELECT * FROM hostile_copy."{n}"')  # nosec B608
                break
            except OperationalError:  # a worker of the app was writing: after it
                db.rollback()
        self.mark = self._written()

    def _written(self):
        """Moves with every row PostgreSQL writes, whoever writes it."""
        return D.db.execute_sql("SELECT pg_current_wal_insert_lsn()").fetchone()[0]

    # -- asking ---------------------------------------------------------------------

    def ask(self, client, path, method, **kw):
        """The status, 500 for an exception let out; ``why`` says which."""
        self.count += 1
        data = kw.get("data")
        self.sent = data.encode() if isinstance(data, str) else data
        self.why = ""

        def note(_sender, exception, **_kw):
            self.why = where(exception)

        from flask import got_request_exception

        logged = []
        import neezer.webui as webui

        with got_request_exception.connected_to(note, self.app), mock.patch.object(
            webui.logger, "error", lambda *a, **k: logged.append(_current())
        ):
            began = time.monotonic()
            try:
                answer = client.open(path, method=method, **kw)
                size = 0
                for chunk in answer.response:
                    size += len(chunk)
                    if size > 1 << 20:
                        break
                answer.close()
                status = answer.status_code
            except Exception as exc:
                status, self.why = 500, where(exc)
            self.slow = time.monotonic() - began
        if status == 500 and logged:
            self.why = logged[-1] or self.why
        if self.slow > 2:
            self.slowest = getattr(self, "slowest", [])
            self.slowest.append((round(self.slow, 1), method, path[:90]))
        return status

    def routes(self):
        out = []
        for rule in self.app.url_map.iter_rules():
            if not rule.rule.startswith(("/api/", "/rest/")) or self.SKIP.search(rule.endpoint):
                continue
            if rule.rule.endswith(".view"):
                continue  # the same view as without it
            for method in sorted(rule.methods - {"HEAD", "OPTIONS"}):
                if rule.rule.startswith("/rest/") and method == "POST":
                    continue
                out.append(Route(self, rule, method))
        return sorted(out, key=lambda r: r.name)

    def close(self):
        if not self.sqlite:
            D.db.rollback()
            D.db.execute_sql("DROP SCHEMA hostile_copy CASCADE")
        D.release_database()
        self.patches.close()
        shutil.rmtree(self.dir, ignore_errors=True)


def _current():
    import sys

    exc = sys.exc_info()[1]
    return where(exc) if exc is not None else ""


def where(exc):
    """``Error: text (file:line)``, the line being the last of ours."""
    at, tb = "", exc.__traceback__
    while tb is not None:
        name = tb.tb_frame.f_code.co_filename
        if "/neezer/" in name and "site-packages" not in name:
            at = f"{name.rsplit('/neezer/', 1)[1]}:{tb.tb_lineno}"
        tb = tb.tb_next
    return f"{type(exc).__name__}: {str(exc)[:70]!r} ({at})"


def seeded(seed, n):
    """A draw of ``n`` values, the same at every run."""
    rng = random.Random(seed)
    return lambda values: rng.sample(values, min(n, len(values)))
