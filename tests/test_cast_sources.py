# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""« Diffuser » on a server with no Deezer: a title that is not on the disk is
brought by whichever provider holds it, for the account that drives the screen."""

import os
import shutil
import tempfile
import unittest
import uuid
from unittest import mock

from neezer import access, archiver, downloads, sources
from neezer.db import Track, User, now
from neezer.deezer import library
from neezer.deezer.workload import Priority
from neezer.webui import cast as C

from . import test_cast, test_remote


class CastSourcesTestCase(unittest.TestCase):
    _login = test_remote.RemoteTestCase._login
    _create = test_cast.CastTestCase._create
    _token = test_cast.CastTestCase._token
    _cmd = test_cast.CastTestCase._cmd
    _play = test_cast.CastTestCase._play
    _sync = test_cast.CastTestCase._sync
    _until = test_cast.CastTestCase._until

    def setUp(self):
        test_remote.RemoteTestCase.setUp(self)
        self.assertIsNone(getattr(self.app, "deezer", None))
        self.assertEqual([p.id for p in self.app.providers.all()], ["fake"])
        self.fake = self.app.providers.get("fake")
        access.set_grants("fake", access.ANONYMOUS, "*", [access.ALL])
        self.fake.catalog = {f"r{i}": {"title": f"T{i}"} for i in range(4)}
        self.archive = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.archive, True)
        self.tv = self.app.test_client()

    def tearDown(self):
        self.assertTrue(downloads.of(self.app).wait())
        test_remote.RemoteTestCase.tearDown(self)

    def row(self, ref):
        root = library.get_root_folder(self.archive)
        artist = library.upsert_artist(7, "A")
        album = library.upsert_album(8, "B", artist, None)
        t = Track.create(
            id=uuid.uuid4(), disc=1, number=1, title=ref, duration=100, has_art=False, album=album,
            artist=artist, bitrate=0, path=os.path.join(self.archive, "x", f"{ref}.wav"),
            created=now(), last_modification=0, root_folder=root, folder=root,
        )
        sources.attach(t, "fake", ref)
        return t

    def cast(self, *refs, client=None):
        """The screen's address and the ``m`` of the first of these titles."""
        link = self._create(client=client)
        rows = [{"deezer_id": str(self.row(r).id), "title": r, "duration": 100} for r in refs]
        self.assertEqual(self._cmd(link, "play_queue", client=client, tracks=rows).status_code, 200)
        r = self._sync(link).get_json()
        return link, r, f"/api/cast/{self._token(link)}/audio/{r['title']['m']}"

    def spy(self):
        asked = []
        real = archiver.queue_refs

        def queue_refs(app, pairs, priority=Priority.BULK):
            asked.extend((pid, ref, priority) for pid, ref in pairs)
            return real(app, pairs, priority)

        p = mock.patch.object(archiver, "queue_refs", queue_refs)
        p.start()
        self.addCleanup(p.stop)
        return asked

    @unittest.skipUnless(test_cast.HAS_FFMPEG, "needs ffmpeg")
    def test_a_television_with_no_opus_gets_a_title_nobody_had_on_disk(self):
        asked = self.spy()
        for i, (q, head) in enumerate((("AAC_128", b""), ("MP3_192", b""), ("OPUS_128", b"OggS"))):
            with self.subTest(q=q):
                _link, _r, audio = self.cast(f"r{i}")
                before = len(asked)
                first = self.tv.get(f"{audio}?q={q}&ready=1")
                self.assertEqual((first.status_code, first.get_json()["ready"]), (200, "wait"))
                self.assertEqual(asked[before], ("fake", f"r{i}", Priority.USER))
                self._until(
                    lambda: self.tv.get(f"{audio}?q={q}&ready=1").get_json()["ready"] == "ready"
                )
                r = self.tv.get(f"{audio}?q={q}")
                self.assertEqual(r.status_code, 200)
                self.assertGreater(len(r.data), 400)
                self.assertTrue(r.data.startswith(head))
                r.close()
        self.assertEqual(self.fake.calls["fetch"], 3)

    def test_the_element_that_asks_too_early_is_told_to_come_back(self):
        _link, _r, audio = self.cast("r0")
        with mock.patch.object(self.fake, "archive", lambda *a: None):
            self.assertEqual(self.tv.get(f"{audio}?q=OPUS_128").status_code, 503)
            self.assertEqual(self.tv.get(f"{audio}?q=AAC_128").status_code, 503)

    def test_the_next_title_is_fetched_ahead_behind_everybody(self):
        asked = self.spy()
        link, r, _audio = self.cast("r0", "r1")
        self.assertEqual(asked, [])
        self._cmd(link, "seek", t=95)
        r = self._sync(link).get_json()
        self._sync(link, n=r["n"], j=r["j"], p=95, d=100, s="playing")
        self.assertEqual(asked, [("fake", "r1", Priority.PREFETCH)])

    def test_a_fallback_is_not_asked_before_somebody_waits(self):
        asked = self.spy()
        link, r, audio = self.cast("r0", "r1")
        with mock.patch.object(archiver, "automatic", lambda app, pid: False):
            self._cmd(link, "seek", t=95)
            r = self._sync(link).get_json()
            self._sync(link, n=r["n"], j=r["j"], p=95, d=100, s="playing")
            self.assertEqual(asked, [])
            self.assertEqual(self.tv.get(f"{audio}?q=AAC_128&ready=1").get_json()["ready"], "wait")
        self.assertEqual([x[2] for x in asked], [Priority.USER])

    def test_the_rights_are_the_drivers_on_that_very_source(self):
        asked = self.spy()
        _link, _r, audio = self.cast("r0")
        bob = User.get(User.name == "bob")
        access.set_grants("fake", access.ANONYMOUS, "*", [f"u:{bob.id}"])
        r = self.tv.get(f"{audio}?q=AAC_128&ready=1")
        self.assertEqual((r.status_code, r.get_json()["ready"]), (404, "failed"))
        access.set_grants("fake", access.ANONYMOUS, "*", [access.ALL])
        self.app.providers.set_enabled("fake", False)
        self.assertEqual(self.tv.get(f"{audio}?q=AAC_128&ready=1").status_code, 404)
        self.assertEqual(asked, [])

    def test_a_title_its_source_no_longer_has_is_passed(self):
        _link, _r, audio = self.cast("r0")
        self.fake.gone.add("r0")
        self.assertEqual(self.tv.get(f"{audio}?q=AAC_128&ready=1").get_json()["ready"], "wait")
        self.assertTrue(downloads.of(self.app).wait())
        r = self.tv.get(f"{audio}?q=AAC_128&ready=1")
        self.assertEqual((r.status_code, r.get_json()["ready"]), (404, "failed"))

    def test_an_outage_is_no_verdict(self):
        _link, _r, audio = self.cast("r0")
        self.fake.go_down()
        for _ in range(2):
            self.assertEqual(self.tv.get(f"{audio}?q=AAC_128&ready=1").get_json()["ready"], "wait")
            self.assertTrue(downloads.of(self.app).wait())
        self.fake.come_back()
        self.tv.get(f"{audio}?q=AAC_128&ready=1")
        self.assertTrue(downloads.of(self.app).wait())
        self.assertTrue(C._on_disk(Track.get(Track.title == "r0")))


if __name__ == "__main__":
    unittest.main()
