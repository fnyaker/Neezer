# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The admin pages ask for files that exist.

``layout.html`` asked for ``css/neezer.css`` and ``js/neezer.js`` while the
files were still named after the project this one was forked from: both were a
404 on every admin page, and the script is what turns "Log out", "Scan" and
every delete confirmation into a POST carrying the CSRF token.
"""

import os
import re
import unittest

import neezer

PACKAGE = os.path.dirname(neezer.__file__)
TEMPLATES = os.path.join(PACKAGE, "templates")
STATIC = os.path.join(PACKAGE, "static")

_STATIC_REF = re.compile(
    r"url_for\(\s*['\"]static['\"]\s*,\s*filename\s*=\s*['\"]([^'\"]+)['\"]"
)


def _references():
    found = []
    for directory, _dirs, names in os.walk(TEMPLATES):
        for name in sorted(names):
            path = os.path.join(directory, name)
            with open(path, encoding="utf-8") as handle:
                for filename in _STATIC_REF.findall(handle.read()):
                    found.append((os.path.relpath(path, TEMPLATES), filename))
    return found


class AdminStaticTestCase(unittest.TestCase):
    def test_every_static_file_a_template_names_exists(self):
        references = _references()
        # layout.html alone names four (icon, two stylesheets, two scripts).
        self.assertGreaterEqual(len(references), 5)
        missing = [
            f"{template} -> static/{filename}"
            for template, filename in references
            if not os.path.isfile(os.path.join(STATIC, filename))
        ]
        self.assertEqual(missing, [])

    def test_the_admin_script_carries_the_csrf_post(self):
        with open(os.path.join(TEMPLATES, "layout.html"), encoding="utf-8") as handle:
            scripts = [f for f in _STATIC_REF.findall(handle.read()) if f.endswith(".js")]
        own = [f for f in scripts if "bootstrap" not in f]
        self.assertEqual(len(own), 1)
        with open(os.path.join(STATIC, own[0]), encoding="utf-8") as handle:
            self.assertIn("csrfPost", handle.read())


if __name__ == "__main__":
    unittest.main()
