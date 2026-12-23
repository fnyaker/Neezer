"""What a person's gesture costs the SERVER, readable from outside.

``perf_api.py --serve --load`` wraps the application in :class:`LoadMeter`; then
``GET /__load`` answers the totals since the start. A bench reads it before and
after an action, and the difference is the action's:

- ``requests``, ``bytes_out``: what was asked, and the bytes of the bodies sent;
- ``sql``: the statements run to answer a request (the number an N+1 moves);
- ``background_sql``: those of the server's own jobs, which start 45 to 180 s after
  the boot and land in whichever gesture is being measured;
- ``covers_sql``: those of ``sql`` run for a picture (``/api/cover/``), whose number
  follows what had time to come into view;
- ``cpu_s``: user + system seconds of the process;
- ``read_bytes``, ``write_bytes``: what it moved through files and sockets
  (``rchar``/``wchar``: the page cache does not hide a read);
- ``rss_kb``: its memory now.

The first three are counts, equal on a fast and a slow machine: they can hold a
verdict. The CPU cannot; it is there to be read next to a control.
"""

import json
import os
import threading

import peewee


def _process():
    with open("/proc/self/stat") as f:
        fields = f.read().rpartition(")")[2].split()
    with open("/proc/self/io") as f:
        io = dict(line.split(": ") for line in f.read().splitlines())
    ticks = int(fields[11]) + int(fields[12])
    return {
        "cpu_s": ticks / os.sysconf("SC_CLK_TCK"),
        "rss_kb": int(fields[21]) * os.sysconf("SC_PAGE_SIZE") // 1024,
        "read_bytes": int(io["rchar"]),
        "write_bytes": int(io["wchar"]),
    }


class LoadMeter:
    def __init__(self, app):
        self._app = app
        self._lock = threading.Lock()
        self._totals = {"requests": 0, "bytes_out": 0, "sql": 0, "covers_sql": 0, "background_sql": 0}
        self._here = threading.local()
        original = peewee.Database.execute_sql

        def execute_sql(db, *args, **kwargs):
            asked = getattr(self._here, "path", None)
            self._add("background_sql" if asked is None else "sql", 1)
            if (asked or "").startswith("/api/cover/"):
                self._add("covers_sql", 1)
            return original(db, *args, **kwargs)

        peewee.Database.execute_sql = execute_sql

    def _add(self, key, value):
        with self._lock:
            self._totals[key] += value

    def __call__(self, environ, start_response):
        if environ.get("PATH_INFO") == "/__load":
            with self._lock:
                body = json.dumps({**self._totals, **_process()}).encode()
            start_response(
                "200 OK",
                [
                    ("Content-Type", "application/json"),
                    ("Content-Length", str(len(body))),
                    ("Cache-Control", "no-store"),
                ],
            )
            return [body]
        self._add("requests", 1)
        self._here.path = environ.get("PATH_INFO", "")
        try:
            return self._counted(self._app(environ, start_response))
        finally:
            self._here.path = None

    def _counted(self, body):
        try:
            for chunk in body:
                self._add("bytes_out", len(chunk))
                yield chunk
        finally:
            if hasattr(body, "close"):
                body.close()
