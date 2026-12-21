"""tools/wirelog.py: the wire contract's recorder never leaks and never eats a body."""

import io
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "tools"))

from wirelog import WireLog  # noqa: E402

class CountingApp:
    """Counts the requests it handled (a write it applied), answers 200."""

    def __init__(self):
        self.handled = []

    def __call__(self, environ, start_response):
        length = int(environ.get("CONTENT_LENGTH") or 0)
        body = environ["wsgi.input"].read(length) if length else b""
        self.handled.append((environ["REQUEST_METHOD"], environ["PATH_INFO"], body))
        start_response("200 OK", [("Content-Type", "application/json")])
        return [b'{"ok": true}']


def echo_app(environ, start_response):
    """Answers with the body it read, so a consumed stream shows."""
    length = int(environ.get("CONTENT_LENGTH") or 0)
    body = environ["wsgi.input"].read(length) if length else b""
    start_response("201 Created", [("Content-Type", "application/octet-stream")])
    return [body]


def call(app, method="GET", path="/api/x", query="", body=b"", kind="", headers=None):
    environ = {
        "REQUEST_METHOD": method,
        "PATH_INFO": path,
        "QUERY_STRING": query,
        "CONTENT_LENGTH": str(len(body)) if body else "",
        "CONTENT_TYPE": kind,
        "wsgi.input": io.BytesIO(body),
    }
    environ.update(headers or {})
    status = []
    out = b"".join(app(environ, lambda s, h, e=None: status.append(s)))
    return status[0], out


class WireLogTest(unittest.TestCase):
    def setUp(self):
        handle, self.path = tempfile.mkstemp(suffix=".jsonl")
        os.close(handle)
        self.app = WireLog(echo_app, self.path)

    def tearDown(self):
        os.unlink(self.path)

    def lines(self):
        with open(self.path, encoding="utf-8") as handle:
            return [json.loads(line) for line in handle]

    def test_a_json_body_is_logged_by_its_keys_and_still_reaches_the_app(self):
        body = json.dumps({"username": "bench", "password": "Bench1"}).encode()
        status, out = call(self.app, "POST", "/api/login", body=body, kind="application/json")
        self.assertEqual(status, "201 Created")
        self.assertEqual(out, body, "the app read the whole body after the log did")
        (line,) = self.lines()
        self.assertEqual(line["b"], ["password", "username"])
        self.assertEqual(line["s"], 201)
        self.assertNotIn("Bench1", open(self.path, encoding="utf-8").read())

    def test_credential_values_in_the_query_are_redacted(self):
        call(self.app, query="u=bench&p=enc:42&t=abc&s=salt&arl=xyz&access_token=q&limit=5")
        (line,) = self.lines()
        self.assertEqual(line["q"]["u"], ["bench"])
        self.assertEqual(line["q"]["limit"], ["5"])
        for key in ("p", "t", "s", "arl", "access_token"):
            self.assertEqual(line["q"][key], ["…"], key)
        text = open(self.path, encoding="utf-8").read()
        for secret in ("enc:42", "abc", "salt", "xyz"):
            self.assertNotIn(secret, text)

    def test_the_priority_headers_are_kept_and_nothing_else(self):
        call(
            self.app,
            headers={
                "HTTP_X_NS_BACKGROUND": "1",
                "HTTP_PRIORITY": "u=5, i",
                "HTTP_RANGE": "bytes=0-",
                "HTTP_IF_NONE_MATCH": '"etag"',
                "HTTP_COOKIE": "session=secret",
            },
        )
        (line,) = self.lines()
        self.assertEqual(
            line["h"],
            {"X-NS-Background": "1", "Priority": "u=5, i", "Range": "bytes=0-", "If-None-Match": True},
        )
        self.assertNotIn("secret", open(self.path, encoding="utf-8").read())

    def test_lines_come_in_the_order_the_server_took_the_requests(self):
        for path in ("/api/a", "/api/b", "/api/c"):
            call(self.app, path=path)
        self.assertEqual([line["p"] for line in self.lines()], ["/api/a", "/api/b", "/api/c"])

    def test_a_form_and_a_non_object_body_are_named_not_dumped(self):
        call(self.app, "POST", body=b"password=x", kind="application/x-www-form-urlencoded")
        call(self.app, "POST", body=b"[1, 2]", kind="application/json")
        form, array = self.lines()
        self.assertEqual(form["b"], "form")
        self.assertEqual(array["b"], "list")



class FaultTest(unittest.TestCase):
    """The test-only failures of a wire contract (``--fault-file``)."""

    def setUp(self):
        handle, self.log = tempfile.mkstemp(suffix=".jsonl")
        os.close(handle)
        handle, self.rules = tempfile.mkstemp(suffix=".json")
        os.close(handle)
        self.inner = CountingApp()
        self.app = WireLog(self.inner, self.log, faults=self.rules)

    def tearDown(self):
        os.unlink(self.log)
        os.unlink(self.rules)

    def write_rules(self, rules):
        with open(self.rules, "w", encoding="utf-8") as handle:
            json.dump(rules, handle)

    def lines(self):
        with open(self.log, encoding="utf-8") as handle:
            return [json.loads(line) for line in handle]

    def test_the_file_starts_empty_so_no_rule_survives_a_restart(self):
        with open(self.rules, encoding="utf-8") as handle:
            self.assertEqual(json.load(handle), [])
        status, _ = call(self.app, "DELETE", "/api/playlist/1/tracks")
        self.assertEqual(status, "200 OK")

    def test_after_applies_the_write_then_answers_the_failure_once(self):
        self.write_rules([{"m": "DELETE", "p": "/api/playlist/1/tracks", "status": 503, "when": "after"}])
        body = json.dumps({"indexes": [0], "version": 3}).encode()
        status, out = call(self.app, "DELETE", "/api/playlist/1/tracks", body=body, kind="application/json")
        self.assertEqual(status, "503 SERVICE UNAVAILABLE")
        self.assertEqual(json.loads(out)["fault"], "after")
        self.assertEqual(self.inner.handled, [("DELETE", "/api/playlist/1/tracks", body)], "the write was applied")
        status, _ = call(self.app, "DELETE", "/api/playlist/1/tracks", body=body, kind="application/json")
        self.assertEqual(status, "200 OK", "a rule is used once")
        first, second = self.lines()
        self.assertEqual((first["s"], first["fault"], first["b"]), (503, "after", ["indexes", "version"]))
        self.assertNotIn("fault", second)

    def test_before_refuses_without_the_app_seeing_the_request(self):
        self.write_rules([{"m": "DELETE", "p": "/api/playlist/1/tracks", "status": 403, "when": "before"}])
        status, _ = call(self.app, "DELETE", "/api/playlist/1/tracks")
        self.assertEqual(status, "403 FORBIDDEN")
        self.assertEqual(self.inner.handled, [])

    def test_a_rule_matches_its_method_and_exact_path_only(self):
        self.write_rules([{"m": "DELETE", "p": "/api/playlist/1/tracks", "status": 503}])
        call(self.app, "GET", "/api/playlist/1/tracks")
        call(self.app, "DELETE", "/api/playlist/1/tracks/x")
        call(self.app, "DELETE", "/api/playlist/12/tracks")
        self.assertEqual(len(self.inner.handled), 3)
        with open(self.rules, encoding="utf-8") as handle:
            self.assertEqual(len(json.load(handle)), 1, "the rule still waits for its request")

    def test_a_malformed_rule_or_file_fails_nothing(self):
        self.write_rules([{"m": "GET", "p": "/api/x", "status": 200}, {"m": "GET", "p": "/api/x", "when": "never", "status": 500}, "x"])
        status, _ = call(self.app, "GET", "/api/x")
        self.assertEqual(status, "200 OK")
        with open(self.rules, "w", encoding="utf-8") as handle:
            handle.write("{not json")
        status, _ = call(self.app, "GET", "/api/x")
        self.assertEqual(status, "200 OK")

    def test_without_a_fault_file_nothing_is_injected(self):
        plain = WireLog(self.inner, self.log)
        self.write_rules([{"m": "GET", "p": "/api/x", "status": 503}])
        status, _ = call(plain, "GET", "/api/x")
        self.assertEqual(status, "200 OK")


if __name__ == "__main__":
    unittest.main()
