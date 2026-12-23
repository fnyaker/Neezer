# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""What a start resumes does not depend on Deezer being configured.

The library jobs a restart cut (analysis, genre vectors, neighbours) work on
the files on disk. They were resumed inside the "Deezer is configured" branch,
so a server with no server account — uploads, the YouTube fallback, members'
own accounts — never picked them up again and never ran its nightly analysis.
"""

import unittest
from unittest import mock

from neezer import web


class _App:
    testing = False

    def __init__(self, archive_dir):
        self.config = {"DEEZER": {"enabled": False, "archive_dir": archive_dir}}


class StartupJobsTestCase(unittest.TestCase):
    LOCAL = (
        "neezer.webui.analysis.resume_if_interrupted",
        "neezer.webui.analysis.schedule_loop",
        "neezer.webui.genre.resume_if_interrupted",
        "neezer.webui.genre.relabel_if_stale",
        "neezer.similar.resume_if_interrupted",
        "neezer.webui.favimport.resume_later",
    )
    ARCHIVE = (
        "neezer.deezer.scheduler.maybe_start",
        "neezer.deezer.diskmigrate.resume_if_interrupted",
        "neezer.deezer.coverstore.autostart",
        "neezer.deezer.episodefiles.start_healing",
        "neezer.trackcredits.start_if_needed",
    )

    def setUp(self):
        self.mocks = {}
        for name in self.LOCAL + self.ARCHIVE:
            patch = mock.patch(name)
            self.mocks[name] = patch.start()
            self.addCleanup(patch.stop)

    def _boot(self, provider, archive_dir=None):
        app = _App(archive_dir)
        with mock.patch("neezer.deezer.get_provider", return_value=provider):
            web.setup_deezer(app)
            web.setup_deezer(app)  # an admin saving an ARL calls it again
        return app

    def test_without_deezer_the_library_jobs_are_still_resumed_once(self):
        app = self._boot(None)
        self.assertIsNone(app.deezer)
        for name in self.LOCAL:
            self.assertEqual(self.mocks[name].call_count, 1, name)
        # What looks after the archive needs an archive folder.
        for name in self.ARCHIVE:
            self.assertEqual(self.mocks[name].call_count, 0, name)

    def test_with_an_archive_and_no_deezer_its_jobs_run_too(self):
        """The nightly scan, the disk repairs, the covers and the credits read
        files: they never needed a Deezer account, only a folder."""
        self._boot(None, "/music")
        for name in self.LOCAL + self.ARCHIVE:
            self.assertEqual(self.mocks[name].call_count, 1, name)

    def test_the_first_arl_of_a_running_server_offers_the_credits_again(self):
        app = self._boot(None, "/music")
        with mock.patch("neezer.deezer.get_provider", return_value=object()):
            web.setup_deezer(app)
            web.setup_deezer(app)
        self.assertEqual(self.mocks["neezer.trackcredits.start_if_needed"].call_count, 2)
        for name in self.ARCHIVE[1:4]:
            self.assertEqual(self.mocks[name].call_count, 1, name)

    def test_with_deezer_everything_starts_once(self):
        provider = object()
        app = self._boot(provider)
        self.assertIs(app.deezer, provider)
        for name in self.LOCAL + self.ARCHIVE:
            self.assertEqual(self.mocks[name].call_count, 1, name)


if __name__ == "__main__":
    unittest.main()
