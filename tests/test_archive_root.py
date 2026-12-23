# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Where the music is kept, decided once and never by a provider.

The upgrade rule first: a configuration that names a folder, under its old key
or its new one, and a database that already holds an archive, keep exactly the
folder they had.
"""

import os
import shutil
import tempfile
import unittest
from unittest import mock

from neezer import archiveroot
from neezer.config import DefaultConfig
from neezer.deezer import library

from .testbase import TestBase


class ArchiveRootTestCase(TestBase):
    def setUp(self):
        super().setUp()
        self.tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.base = {"database_uri": f"sqlite:///{self.tmp}/neezer.db"}
        patch = mock.patch.dict(os.environ)
        patch.start()
        self.addCleanup(patch.stop)
        os.environ.pop(archiveroot.DEFAULT_ENV, None)

    def known(self):
        root = os.path.join(self.tmp, "known")
        os.mkdir(root)
        library.get_root_folder(root)
        return root

    def test_what_the_configuration_names_wins_the_new_key_first(self):
        self.known()
        old = {"archive_dir": "/old"}
        self.assertEqual(archiveroot.resolve(self.base, old), "/old")
        self.assertEqual(archiveroot.resolve(dict(self.base, archive_dir="/new"), old), "/new")

    def test_an_existing_archive_keeps_its_place(self):
        """The [deezer] section went with the subscription: the files did not."""
        root = self.known()
        os.environ[archiveroot.DEFAULT_ENV] = os.path.join(self.tmp, "elsewhere")
        self.assertEqual(archiveroot.resolve(self.base, {}, create=True), root)
        self.assertFalse(os.path.exists(os.path.join(self.tmp, "elsewhere")))

    def test_a_known_folder_that_is_gone_is_not_recreated(self):
        shutil.rmtree(self.known())
        self.assertEqual(archiveroot.resolve(self.base, {}), os.path.join(self.tmp, "archive"))

    def test_a_new_server_gets_one_beside_its_database_or_on_the_volume(self):
        root = archiveroot.resolve(self.base, {}, create=True)
        self.assertEqual(root, os.path.join(self.tmp, "archive"))
        self.assertTrue(os.path.isdir(root))
        os.environ[archiveroot.DEFAULT_ENV] = os.path.join(self.tmp, "volume")
        self.assertEqual(archiveroot.resolve(self.base, {}), os.path.join(self.tmp, "volume"))
        os.environ.pop(archiveroot.DEFAULT_ENV)
        os.environ["XDG_DATA_HOME"] = self.tmp
        self.assertEqual(
            archiveroot.resolve({"database_uri": "postgresql://x/y"}, {}),
            os.path.join(self.tmp, "neezer", "archive"),
        )

    def test_a_folder_nobody_can_write_is_no_folder_and_says_so(self):
        blocked = os.path.join(self.tmp, "file")
        open(blocked, "w").close()
        os.environ[archiveroot.DEFAULT_ENV] = os.path.join(blocked, "archive")
        with self.assertLogs(archiveroot.logger, "WARNING"):
            self.assertIsNone(archiveroot.resolve(self.base, {}, create=True))

    def test_settling_never_writes_into_the_shared_defaults(self):
        class Config(DefaultConfig):
            BASE = dict(DefaultConfig.BASE, archive_dir="/mine")

        config = Config()
        self.assertEqual(archiveroot.settle(config), "/mine")
        self.assertEqual(config.DEEZER["archive_dir"], "/mine")
        self.assertIsNone(DefaultConfig.DEEZER.get("archive_dir"))


if __name__ == "__main__":
    unittest.main()
