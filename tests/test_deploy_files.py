# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The deployment files say what the code does."""

import os
import re
import unittest

from neezer import config as config_module

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def read(name):
    with open(os.path.join(ROOT, name), encoding="utf-8") as f:
        return f.read()


class ConfigSampleTestCase(unittest.TestCase):
    def test_no_inline_comment_after_a_value(self):
        """`RawConfigParser` has no inline comment prefix: uncommenting
        `clean_min_free_gb = 0   ; why` yields the value "0   ; why", which the
        rules reader silently ignores."""
        pattern = re.compile(r"^;?\s*[a-z_0-9]+\s*=\s*\S.*\s;")
        bad = [
            line
            for line in read("config.sample").splitlines()
            if pattern.match(line)
        ]
        self.assertEqual(bad, [])

    def test_announced_cache_defaults_are_the_code_defaults(self):
        text = read("config.sample")
        defaults = config_module.DefaultConfig.WEBAPP
        main = re.search(r"Main cache max size in MB\. Default: (\d+)", text)
        transcode = re.search(r"Transcode cache max size in MB\. Default: (\d+)", text)
        self.assertEqual(int(main.group(1)), defaults["cache_size"])
        self.assertEqual(int(transcode.group(1)), defaults["transcode_cache_size"])


class GunicornDocsTestCase(unittest.TestCase):
    def test_announced_thread_default_is_the_real_one(self):
        conf = read("docker/gunicorn.conf.py")
        real = re.search(r'GUNICORN_THREADS", "(\d+)"', conf).group(1)
        for name in (".env.example", "docker-compose.yml"):
            self.assertIn(f"{real} threads", read(name), name)

    def test_compose_has_no_orphan_deezer_scrobble_comment(self):
        self.assertNotIn("Report what you play back to Deezer", read("docker-compose.yml"))


if __name__ == "__main__":
    unittest.main()
