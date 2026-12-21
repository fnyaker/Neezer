"""What a client really sent, one JSON line per request (the wire contract).

``perf_api.py --serve --request-log FILE`` wraps the application in
:class:`WireLog`. The web app's bench and the native core's real-server tests
then read the same file for the same action, so "the phone sends the same
requests as the web" is a comparison of two recordings, not a belief.

A line holds what decides whether two clients did the same thing, and nothing
that could leak:

- ``m`` the method, ``p`` the path;
- ``q`` the query: every key with its values, except the credential keys
  (Subsonic's ``p``/``t``/``s``, anything named like a password, a token, a
  secret or the Deezer ``arl``), whose values become ``"…"``;
- ``b`` the JSON body's top-level KEYS, sorted (never a value: a body can hold
  a password), ``"form"`` for a form, or ``null``;
- ``h`` the headers a contract is about: ``X-NS-Background``, ``Priority``,
  ``Range`` and whether ``If-None-Match`` was sent;
- ``s`` the response status.

Lines are appended under a lock and flushed one by one, so a reader that
remembers its offset sees each request once, in the order the server took them.

**Faults (test-only).** A contract about a FAILED write needs the real server
to fail, the same way for the web recorder and the native test. ``--fault-file
FILE`` (``perf_api.py --serve`` only: this module ships in ``tools/``, never in
the ``neezer`` package) names a JSON list of rules, each used once:

    {"m": "DELETE", "p": "/api/playlist/<id>/tracks", "status": 503, "when": "after"}

``when: "after"`` lets the application handle the request (the write IS
applied) and answers ``status`` instead of its response — the ambiguous
failure a client must re-read after; ``"before"`` answers ``status`` without
the application ever seeing the request (a refusal). The line logged carries
the status the client got and ``"fault": when``.
"""

import io
import json
import threading
from urllib.parse import parse_qs

# The query keys whose VALUES never reach the file.
_SECRET_EXACT = {"p", "t", "s", "arl"}
_SECRET_PARTS = ("pass", "token", "secret", "arl", "cookie", "session")
_BODY_LIMIT = 1 << 20


def _secret(key):
    lowered = key.lower()
    return lowered in _SECRET_EXACT or any(part in lowered for part in _SECRET_PARTS)


def _query(raw):
    parsed = parse_qs(raw, keep_blank_values=True)
    return {
        key: ["…"] * len(values) if _secret(key) else values
        for key, values in sorted(parsed.items())
    }


def _body(environ):
    """The JSON body's sorted keys; the stream is put back for the app."""
    try:
        length = int(environ.get("CONTENT_LENGTH") or 0)
    except ValueError:
        length = 0
    if length <= 0:
        return None
    if length > _BODY_LIMIT:
        return "large"
    raw = environ["wsgi.input"].read(length)
    environ["wsgi.input"] = io.BytesIO(raw)
    kind = (environ.get("CONTENT_TYPE") or "").split(";")[0].strip().lower()
    if kind == "application/json":
        try:
            data = json.loads(raw or b"null")
        except ValueError:
            return "invalid-json"
        if isinstance(data, dict):
            return sorted(data)
        return type(data).__name__
    if kind in ("application/x-www-form-urlencoded", "multipart/form-data"):
        return "form"
    return "bytes"


def _headers(environ):
    picked = {}
    for name, key in (
        ("X-NS-Background", "HTTP_X_NS_BACKGROUND"),
        # A title the person asked to KEEP (an offline download): what the
        # server reads to fetch it for nobody listening (webui/youtube.py).
        ("X-NS-Download", "HTTP_X_NS_DOWNLOAD"),
        ("Priority", "HTTP_PRIORITY"),
        ("Range", "HTTP_RANGE"),
    ):
        if key in environ:
            picked[name] = environ[key]
    if "HTTP_IF_NONE_MATCH" in environ:
        picked["If-None-Match"] = True
    return picked


class Faults:
    """The rules of a fault file (see the module's docstring), each taken once."""

    WHEN = ("before", "after")

    def __init__(self, path):
        self.path = path
        self.lock = threading.Lock()
        # Emptied at start: a rule never outlives the server it was written for.
        with open(path, "w", encoding="utf-8") as handle:
            handle.write("[]")

    def take(self, method, path):
        """The first rule for this request, removed from the file; else None."""
        with self.lock:
            try:
                with open(self.path, encoding="utf-8") as handle:
                    rules = json.load(handle)
            except (OSError, ValueError):
                return None
            if not isinstance(rules, list):
                return None
            for at, rule in enumerate(rules):
                if not isinstance(rule, dict):
                    continue
                if rule.get("m") != method or rule.get("p") != path:
                    continue
                status = rule.get("status")
                when = rule.get("when", "before")
                if not isinstance(status, int) or not 400 <= status <= 599 or when not in self.WHEN:
                    continue
                del rules[at]
                with open(self.path, "w", encoding="utf-8") as handle:
                    json.dump(rules, handle)
                return {"status": status, "when": when}
            return None


_REASONS = {403: "FORBIDDEN", 404: "NOT FOUND", 429: "TOO MANY REQUESTS", 500: "INTERNAL SERVER ERROR",
            502: "BAD GATEWAY", 503: "SERVICE UNAVAILABLE", 504: "GATEWAY TIMEOUT"}


def _drain(app, environ):
    """Runs the application to the end of its answer, which is thrown away."""
    result = app(environ, lambda status, headers, exc_info=None: (lambda data: None))
    try:
        for _chunk in result:
            pass
    finally:
        close = getattr(result, "close", None)
        if close is not None:
            close()


class WireLog:
    """WSGI middleware: logs each request, then calls the wrapped app."""

    def __init__(self, app, path, faults=None):
        self.app = app
        self.path = path
        self.lock = threading.Lock()
        self.faults = Faults(faults) if faults else None
        # Truncated at start: one file is one server's life.
        with open(path, "w", encoding="utf-8"):
            pass

    def __call__(self, environ, start_response):
        line = {
            "m": environ.get("REQUEST_METHOD", ""),
            "p": environ.get("PATH_INFO", ""),
            "q": _query(environ.get("QUERY_STRING", "")),
            "b": _body(environ),
            "h": _headers(environ),
        }
        fault = self.faults.take(line["m"], line["p"]) if self.faults else None
        if fault is not None:
            if fault["when"] == "after":
                _drain(self.app, environ)
            status = fault["status"]
            line["s"] = status
            line["fault"] = fault["when"]
            self._write(line)
            body = json.dumps({"error": "fault injected", "fault": fault["when"]}).encode()
            start_response(
                f"{status} {_REASONS.get(status, 'ERROR')}",
                [("Content-Type", "application/json"), ("Content-Length", str(len(body)))],
            )
            return [body]

        def recording_start_response(status, headers, exc_info=None):
            try:
                line["s"] = int(status.split(" ", 1)[0])
            except ValueError:
                line["s"] = status
            self._write(line)
            if exc_info is not None:
                return start_response(status, headers, exc_info)
            return start_response(status, headers)

        return self.app(environ, recording_start_response)

    def _write(self, line):
        text = json.dumps(line, ensure_ascii=False, sort_keys=True)
        with self.lock:
            with open(self.path, "a", encoding="utf-8") as handle:
                handle.write(text + "\n")
                handle.flush()
