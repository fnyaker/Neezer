# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Small bench and capture tools under tools/ and mobile/tools/."""

import http.client
import importlib.util
import threading
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def load(name, relative):
    spec = importlib.util.spec_from_file_location(name, ROOT / relative)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class ToneServerRangeTestCase(unittest.TestCase):
    SIZE = 5000

    def setUp(self):
        tone = load("tone_server", "mobile/tools/tone-server.py")
        tone.Handler.flac = bytes(i % 251 for i in range(self.SIZE))
        self.flac = tone.Handler.flac
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), tone.Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)

    def get(self, range_header):
        conn = http.client.HTTPConnection("127.0.0.1", self.server.server_port, timeout=10)
        conn.request("GET", "/api/stream/x", headers={"Range": range_header})
        response = conn.getresponse()
        body = response.read()
        headers = dict(response.getheaders())
        conn.close()
        return response.status, headers, body

    def test_suffix_range_is_the_last_bytes(self):
        status, headers, body = self.get("bytes=-1000")
        self.assertEqual(status, 206)
        self.assertEqual(body, self.flac[-1000:])
        self.assertEqual(headers["Content-Range"], f"bytes 4000-4999/{self.SIZE}")

    def test_start_past_the_end_is_416(self):
        status, headers, body = self.get(f"bytes={self.SIZE + 10}-")
        self.assertEqual(status, 416)
        self.assertEqual(headers["Content-Range"], f"bytes */{self.SIZE}")
        self.assertEqual(body, b"")

    def test_ordinary_ranges_are_unchanged(self):
        status, headers, body = self.get("bytes=100-199")
        self.assertEqual((status, body), (206, self.flac[100:200]))
        status, _, body = self.get("bytes=4900-")
        self.assertEqual((status, body), (206, self.flac[4900:]))


class HarCatalogRedactionTestCase(unittest.TestCase):
    def test_form_encoded_body_is_redacted(self):
        har = load("har_to_catalog", "tools/deezer_explore/har_to_catalog.py")
        entry = {
            "request": {
                "method": "POST",
                "url": "https://api.deezer.com/user/me/x",
                "postData": {
                    "mimeType": "application/x-www-form-urlencoded",
                    "text": "access_token=SECRETVALUE123&limit=10",
                },
            }
        }
        _group, _method, payload = har._classify(entry)
        self.assertNotIn("SECRETVALUE123", repr(payload))
        self.assertEqual(payload["limit"], "10")

    def test_opaque_body_is_described_not_copied(self):
        har = load("har_to_catalog", "tools/deezer_explore/har_to_catalog.py")
        text = "\x00binary-with-token-abcdef"
        self.assertNotIn("token", har._redact_text_body(text))


if __name__ == "__main__":
    unittest.main()


class CiGradleRetryTestCase(unittest.TestCase):
    """mobile/tools/ci-gradle.sh retries only a resolution failure on a 429."""

    def run_with(self, log_text):
        import os
        import stat
        import subprocess
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            calls = os.path.join(tmp, "calls")
            for name, body in (
                ("gradle", f'echo x >> "{calls}"\ncat <<\'LOG\'\n{log_text}\nLOG\nexit 1\n'),
                ("sleep", "exit 0\n"),
            ):
                path = os.path.join(tmp, name)
                with open(path, "w") as f:
                    f.write("#!/bin/sh\n" + body)
                os.chmod(path, os.stat(path).st_mode | stat.S_IXUSR)
            env = {
                "PATH": tmp + os.pathsep + os.environ["PATH"],
                "RUNNER_TEMP": tmp,
            }
            proc = subprocess.run(
                ["bash", str(ROOT / "mobile/tools/ci-gradle.sh"), "x"],
                env=env, capture_output=True, text=True, timeout=60,
            )
            with open(calls) as f:
                return proc.returncode, len(f.read().splitlines())

    def test_a_failing_test_beside_a_429_is_not_retried(self):
        code, calls = self.run_with(
            "Could not GET 'https://repo/x'. Received status code 429\n"
            "There were failing tests. See the report"
        )
        self.assertEqual((code, calls), (1, 1))

    def test_a_resolution_429_is_retried_three_times(self):
        code, calls = self.run_with(
            "Could not GET 'https://repo/x'. Received status code 429\n"
            "Could not resolve org.robolectric:android-all"
        )
        self.assertEqual((code, calls), (1, 3))


class CpuBaselineClassifyTestCase(unittest.TestCase):
    def setUp(self):
        self.mod = load("check_cpu_baseline", "desktop/tools/check_cpu_baseline.py")

    def test_vex_behind_a_segment_prefix_is_avx(self):
        self.assertIn("avx", self.mod.classify("64 c5 f9 6f 00", "vmovdqa", "(%rax),%xmm0"))

    def test_plain_vex_is_still_avx(self):
        self.assertIn("avx", self.mod.classify("c5 f9 6f 00", "vmovdqa", "(%rax),%xmm0"))

    def test_baseline_instructions_stay_inside_the_floor(self):
        self.assertEqual(self.mod.classify("48 89 e5", "mov", "%rsp,%rbp"), [])
        self.assertEqual(self.mod.classify("0f 01 c1", "vmcall", ""), [])
        self.assertEqual(self.mod.classify("0f 00 e0", "verr", "%ax"), [])
