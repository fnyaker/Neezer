# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""access: a first-run ``meta`` write that loses the race to another request
updates the row instead of failing (the loser got an empty snapshot: every
provider refused for that request)."""

import os
import tempfile
import unittest
from unittest import mock

from neezer import access
from neezer.db import Meta, init_database, release_database


class MetaSetRaceTestCase(unittest.TestCase):
    def setUp(self):
        self.file = tempfile.mkstemp(suffix=".db")
        init_database("sqlite:///" + self.file[1])

    def tearDown(self):
        release_database()
        os.close(self.file[0])
        for suffix in ("", "-wal", "-shm"):
            try:
                os.remove(self.file[1] + suffix)
            except OSError:
                pass

    def test_the_loser_of_the_race_updates(self):
        # The other request wrote the key between this one's read and its write.
        Meta.create(key="acc.race", value="theirs")
        real = Meta.get_or_none
        calls = []

        def not_yet(*args, **kwargs):
            calls.append(1)
            return None if len(calls) == 1 else real(*args, **kwargs)

        with mock.patch.object(Meta, "get_or_none", not_yet):
            access._meta_set("acc.race", "ours")

        self.assertEqual(Meta["acc.race"].value, "ours")
        # The connection is still usable (no transaction left broken).
        access._meta_set("acc.other", "1")
        self.assertEqual(access._meta_get("acc.other"), "1")

    def test_plain_set_and_overwrite(self):
        access._meta_set("acc.k", "1")
        access._meta_set("acc.k", "2")
        self.assertEqual(access._meta_get("acc.k"), "2")


if __name__ == "__main__":
    unittest.main()
