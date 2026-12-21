"""tools/wirelog.py: the wire contract's recorder never leaks and never eats a body."""

import io
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "tools"))

from wirelog import WireLog  # noqa: E402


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


if __name__ == "__main__":
    unittest.main()
