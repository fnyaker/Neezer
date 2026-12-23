# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Archiving asks each title's own source, through the interface, and an
automatic pass asks only the source that leads (``neezer/archiver.py``)."""

import os
import unittest
import uuid
from unittest import mock

from neezer import archiver, sources
from neezer.db import Track, TrackSource, now
from neezer.deezer import library
from neezer.deezer import youtube as yt
from neezer.deezer.workload import Priority
from neezer.providers import keep
from neezer.providers.errors import Gone, ProviderUnavailable
from neezer.providers.fake import FakeProvider
from neezer.providers.youtube import YoutubeAdapter

from . import test_youtube as _yt


class ArchiverTestCase(unittest.TestCase):
    # The YouTube tests' server, without inheriting its tests.
    tearDown = _yt.YoutubeTestCase.tearDown
    _login = _yt.YoutubeTestCase._login
    _search = _yt.YoutubeTestCase._search
    _fake_download = _yt.YoutubeTestCase._fake_download

    def setUp(self):
        _yt.YoutubeTestCase.setUp(self)
        self.fakep = self.app.providers.get("fake")
        self.fakep.catalog = {f"r{i}": {"title": f"T{i}"} for i in range(4)}
        self._fake_download()
        self._login()

    def lead_with_youtube(self):
        self.app.providers.register(YoutubeAdapter())
        self.app.providers.set_enabled("fake", False)

    def row(self, ref="r0", provider="fake"):
        root = library.get_root_folder(self.archive)
        artist = library.upsert_artist(7, "A")
        album = library.upsert_album(8, "B", artist, None)
        t = Track.create(
            id=uuid.uuid4(), disc=1, number=1, title=ref, duration=1, has_art=False, album=album,
            artist=artist, bitrate=0, path=os.path.join(self.archive, "x", f"{ref}.wav"),
            created=now(), last_modification=0, root_folder=root, folder=root,
        )
        if provider:
            sources.attach(t, provider, ref)
        return t

    # -- a provider with nothing of its own -----------------------------------------

    def test_a_like_archives_a_title_of_any_leading_source(self):
        t = self.row()
        self.assertEqual(self.client.post("/api/favorite", json={"id": str(t.id)}).status_code, 200)
        self.assertTrue(keep.wait())
        t = Track.get_by_id(t.id)
        self.assertTrue(os.path.isfile(t.path))
        self.assertGreater(t.last_modification, 0)
        self.assertEqual(self.fakep.calls["fetch"], 1)
        # Again, whoever asks: the file is there, nobody is asked.
        archiver.archive(self.app, t)
        self.assertEqual(self.fakep.calls["fetch"], 1)

    def test_a_title_the_source_no_longer_has_is_that_source_s_verdict(self):
        t = self.row()
        self.fakep.gone.add("r0")
        with self.assertRaises(Gone):
            archiver.archive(self.app, t)
        self.assertIsNotNone(TrackSource.get(TrackSource.track == t.id).unavailable)

    def test_an_outage_is_no_verdict_and_leaves_nothing_behind(self):
        t = self.row()
        self.fakep.go_down()
        with self.assertRaises(ProviderUnavailable):
            archiver.archive(self.app, t)
        self.assertIsNone(TrackSource.get(TrackSource.track == t.id).unavailable)
        self.fakep.come_back()
        with mock.patch.object(FakeProvider, "fetch", lambda s, r, o, dest: open(dest, "wb").close()):
            with self.assertRaises(ProviderUnavailable):  # not audio: never published
                archiver.archive(self.app, t)
        self.assertEqual([f for _d, _s, files in os.walk(self.archive) for f in files], [])

    def test_the_next_title_goes_before_the_playlist_and_the_queue_is_bounded(self):
        order = []
        gate = mock.patch.object(FakeProvider, "archive", lambda s, app, t, ref: order.append(ref))
        for i in range(4):
            self.row(f"r{i}")
        # A queue of its own: the previous test's idle worker waits on the other.
        for name, fresh in (("_jobs", keep.queue.PriorityQueue()), ("_pending", {})):
            p = mock.patch.object(keep, name, fresh)
            p.start()
            self.addCleanup(p.stop)
        with gate, mock.patch.object(keep, "QUEUE_MAX", 3), mock.patch.object(
            keep.threading, "Thread", mock.MagicMock()
        ):
            keep._worker = None
            pairs = [("fake", f"r{i}") for i in range(4)]
            self.assertEqual(archiver.queue_refs(self.app, pairs), 3)
            self.assertEqual(archiver.pending(self.app), 3)
            # Already waiting: it moves to the front, not refused, not twice.
            self.assertEqual(archiver.queue_refs(self.app, [("fake", "r2")], Priority.PREFETCH), 1)
            self.assertEqual(archiver.pending(self.app), 3)
        with gate:
            keep._worker = None
            keep.enqueue(self.app, self.fakep, ["r2"], Priority.BULK)
            self.assertTrue(keep.wait())
        self.assertEqual(order, ["r2", "r0", "r1"])

    def test_the_scan_never_takes_a_title_to_fetch_for_a_lost_upload(self):
        """It knew Deezer's and YouTube's ids only: a like of any other source
        not archived yet was deleted by the nightly scan, playlists included."""
        from neezer.deezer.local import scan_local

        liked, upload = self.row("r0"), self.row("gone", provider=None)
        with open(os.path.join(self.archive, "something"), "w"):
            pass
        self.assertEqual(scan_local(self.archive)["removed"], 1)
        self.assertIsNotNone(Track.get_or_none(Track.id == liked.id))
        self.assertIsNone(Track.get_or_none(Track.id == upload.id))

    def test_an_upload_has_nobody_to_ask(self):
        t = self.row(provider=None)
        self.assertEqual(archiver.queue(self.app, [t]), 0)
        self.assertEqual(self.client.post("/api/download", json={"ids": [str(t.id)]}).status_code, 400)

    # -- YouTube: a fallback, then alone ----------------------------------------------

    def liked_hit(self):
        hit = self._search()[0]["deezer_id"]
        self.assertEqual(self.client.post("/api/favorite", json={"id": hit}).status_code, 200)
        self.assertTrue(yt.wait_bulk())
        return hit

    def test_as_a_fallback_a_like_or_a_preload_asks_it_nothing(self):
        """A server with Deezer is exactly what it was."""
        self.app.providers.register(YoutubeAdapter())
        hit = self.liked_hit()
        rv = self.client.post("/api/download", json={"ids": [hit], "why": "prefetch"})
        self.assertEqual(rv.get_json()["queued"], 0)
        self.assertTrue(yt.wait_bulk())
        self.assertEqual(self.downloads, [])
        # « Télécharger » is somebody asking.
        self.assertEqual(self.client.post("/api/download", json={"ids": [hit]}).get_json()["queued"], 1)
        self.assertTrue(yt.wait_bulk())
        self.assertEqual(self.downloads, ["fa5IWHDbftI"])

    @unittest.skipUnless(_yt.HAS_FFMPEG, "needs ffmpeg")
    def test_alone_a_like_a_preload_and_the_sweep_archive(self):
        self.lead_with_youtube()
        hit = self.liked_hit()
        self.assertEqual(self.downloads, ["fa5IWHDbftI"])
        other = self._search()[1]["deezer_id"]
        rv = self.client.post("/api/download", json={"ids": [other], "why": "prefetch"})
        self.assertEqual(rv.get_json()["queued"], 1)
        self.assertTrue(yt.wait_bulk())
        body = self.client.get("/api/storage").get_json()
        self.assertEqual((body["tracks_total"], body["tracks_archived"]), (2, 2))
        # The file is lost: the sweep brings it back.
        from neezer.db import User
        from neezer.deezer import backfill

        os.remove(Track.get_by_id(uuid.UUID(hit)).path)
        stats = backfill.sweep_for(None, User.get(User.name == "alice"), app=self.app)
        self.assertEqual((stats["total"], stats["archived"]), (1, 1))
        self.assertEqual(len(self.downloads), 3)

    def test_switched_off_it_is_asked_nothing(self):
        self.lead_with_youtube()
        hit = self._search()[0]["deezer_id"]
        self.client.put("/api/youtube/settings", json={"enabled": False})
        rv = self.client.post("/api/download", json={"ids": [hit]})
        self.assertIn(rv.status_code, (400, 503))  # not a row yet, or refused
        self.assertEqual(self.downloads, [])

    def test_the_one_search_box_asks_the_source_that_leads(self):
        self.lead_with_youtube()
        ask = lambda **q: self.client.get("/api/search", query_string={"q": "one more time", **q}).get_json()
        got = ask()["tracks"]
        self.assertEqual([t["youtube_id"] for t in got], ["fa5IWHDbftI", "AIKwmk4mnNw"])
        # The same card /api/youtube/search gives: the clients know one shape.
        self.assertEqual(got, self._search("one more time"))
        self.assertEqual(len(self.fake.calls), 1)
        # The page that asks it itself does not make the library wait for it.
        self.assertEqual(ask(q="something else", lead="0")["tracks"], [])
        self.assertEqual(len(self.fake.calls), 1)
        # It does not answer: the library still does.
        self.fake.error = OSError("down")
        self.assertEqual(ask(q="one more song")["tracks"], [])


if __name__ == "__main__":
    unittest.main()
