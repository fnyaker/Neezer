# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The first play of a title nobody has, from any source (``webui/coldplay.py``):
a hit becomes a row (``neezer/hits.py``), is heard from its first bytes while it
is archived (``livefile.py``, ``providers/keep.py``), and every refusal says why.

The source is ``providers/fake.py``. Nothing waits on a clock: a gate holds its
bytes back, so « heard before the end » is a fact and not a race.
"""

import io
import json
import os
import threading
import unittest
import uuid
from unittest import mock

from PIL import Image

from neezer import access, archiver, catalogues, downloads, hits
from neezer.db import Album, Artist, ArtistRelease, Meta, ProviderGrant, Track, TrackSource, User, now
from neezer.deezer import ids
from neezer.deezer.workload import Priority
from neezer.providers import keep
from neezer.providers.base import RELATED
from neezer.providers.errors import ProviderUnavailable
from neezer.providers.fake import FakeProvider, tiny_wav
from tests.test_archiver import ServerCase


class Gated(FakeProvider):
    """Sends half a title, then waits to be told."""

    def __init__(self, **kw):
        super().__init__(**kw)
        self.gate = threading.Event()
        self.cut = None  # raised at the gate instead of the second half

    def open_stream(self, ref, offer):
        self._enter("open_stream", ref)
        self._track(ref)
        data = tiny_wav()

        def blocks():
            yield data[:1024]
            assert self.gate.wait(60)
            if self.cut:
                raise self.cut
            yield data[1024:]

        return blocks()

    def fetch(self, ref, *args, **kw):
        # A like archives in the background: held too, or it may be on disk
        # before the test looks.
        assert self.gate.wait(60)
        return super().fetch(ref, *args, **kw)

    def fetch_cover(self, ref, size=1000):
        self._enter("fetch_cover", ref)
        out = io.BytesIO()
        Image.new("RGB", (8, 8), "red").save(out, "JPEG")
        return out.getvalue()


def tid(ref):
    return str(ids.entity_uuid("maison", "track", ref))


class FirstPlayCase(ServerCase):
    def setUp(self):
        super().setUp()
        catalog = {
            ref: {
                "title": title, "duration": 1, "number": n, "release_date": "1999-01-02",
                "artists": [{"name": "Ana", "ref": "a1"}], "album": {"name": "Un", "ref": "al1"},
            }
            for n, (ref, title) in enumerate((("t1", "Premier"), ("t2", "Second"), ("t/3 é", "Tiers")), 1)
        }
        self.source = Gated(id="maison", catalog=catalog, name="Maison")
        self.app.providers.register(self.source)
        self.app.providers.set_order(["maison"])
        access.invalidate()  # installed before the server boots, normally
        self.addCleanup(keep._failed.clear)
        self.found = self.search()

    def tearDown(self):
        # What is still being archived ends in this test, not in the next one.
        self.source.gate.set()
        for live in list(keep._live.values()):
            live.wait_start(60, tail=False)
        self.assertTrue(downloads.of(self.app).wait(60))
        super().tearDown()

    def search(self):
        r = self.client.get("/api/search/source/maison?q=ana")
        self.assertEqual(r.status_code, 200, r.data)
        return r.get_json()["tracks"]

    def done(self, ref):
        """Wait for the archive of ``ref`` to end."""
        live = keep._live.get(f"maison:{ref}")
        if live is not None:
            self.source.gate.set()
            self.assertIn(live.wait_start(60, tail=False), ("done", "failed"))

    def row(self, ref):
        return Track.get_or_none(Track.id == tid(ref))


class HitToRowTestCase(FirstPlayCase):
    def test_a_search_writes_nothing_and_a_like_makes_the_row(self):
        self.assertEqual({t["deezer_id"] for t in self.found}, {tid(r) for r in ("t1", "t2", "t/3 é")})
        self.assertEqual(Track.select().where(Track.id == tid("t1")).count(), 0)
        before = dict(self.source.calls)
        r = self.client.post("/api/favorite", json={"id": tid("t1")})
        self.assertEqual(r.status_code, 200, r.data)
        row = self.row("t1")
        self.assertEqual((row.title, row.artist.name, row.album.name, row.year), ("Premier", "Ana", "Un", 1999))
        self.assertEqual((row.last_modification, row.deezer_id, row.youtube_id), (0, None, None))
        link = TrackSource.get(TrackSource.track == row.id)
        self.assertEqual((link.provider, link.ref), ("maison", "t1"))
        self.assertEqual(self.source.calls["search"], before["search"], "the row asked the source")
        # The artist and the album are one for the next title.
        self.assertEqual(archiver.materialize(self.app, tid("t2")).album_id, row.album_id)
        self.assertEqual(Artist.select().where(Artist.name == "Ana").count(), 1)
        self.assertEqual(Album.select().where(Album.name == "Un").count(), 1)

    def test_a_restart_does_not_lose_what_was_on_screen(self):
        hits._kept.clear()
        self.assertEqual(archiver.materialize(self.app, tid("t/3 é")).title, "Tiers")
        # A reference no file name can carry is not in the path.
        self.assertNotIn("t/3", self.row("t/3 é").path)

    def test_an_unknown_id_and_a_source_switched_off_make_nothing(self):
        self.assertIsNone(archiver.materialize(self.app, str(uuid.uuid4())))
        self.assertIsNone(archiver.materialize(self.app, "../etc/passwd"))
        self.app.providers.set_sources(enabled={"maison": False})
        self.assertIsNone(archiver.materialize(self.app, tid("t1")))
        self.assertIsNone(self.row("t1"))

    def test_the_cover_of_a_hit_is_its_sources_asked_once(self):
        for _ in range(2):
            r = self.client.get("/api/cover/" + tid("t1"))
            self.assertEqual((r.status_code, r.mimetype), (200, "image/jpeg"))
            self.assertTrue(r.data.startswith(b"\xff\xd8"))
        self.assertEqual(self.source.calls["fetch_cover"], 1)


class ElsewhereTestCase(FirstPlayCase):
    """A cast link, a party and the discovery screens, for a title only this source has."""

    def test_a_cast_link_has_a_title_of_the_source_fetched(self):
        from neezer.webui import cast

        archiver.materialize(self.app, tid("t1"))
        owner = User.get(User.name == "alice")
        title = {"deezer_id": tid("t1")}
        with self.app.test_request_context():
            with mock.patch.object(self.source, "queue_archive", return_value=1) as queued:
                self.assertEqual(cast._fetch(cast._source(title, owner)), "wait")
            self.assertEqual(queued.call_args.args[1:], (["t1"], Priority.USER))
            self.app.providers.set_sources(enabled={"maison": False})
            self.assertEqual(cast._fetch(cast._source(title, owner)), "failed")

    def test_a_party_has_a_title_of_the_source_fetched(self):
        from flask import request

        from neezer.webui import party

        archiver.materialize(self.app, tid("t1"))
        with self.app.test_request_context():
            request.webuser = User.get(User.name == "alice")
            desc = party._resolve_media(tid("t1"))
            self.assertEqual(desc["source"], ("maison", "t1"))
            with mock.patch.object(self.source, "queue_archive", return_value=1) as queued:
                party._request_archive(mock.Mock(), desc)
                party._request_archive(mock.Mock(), desc)
            self.assertEqual(queued.call_args_list, [mock.call(mock.ANY, ["t1"], Priority.USER)])

    def test_a_release_opens_after_a_restart_and_only_for_who_may(self):
        self.source.capabilities = self.source.capabilities | {RELATED}
        ArtistRelease.create(
            provider="maison", ref="al1", artist_ref="a1", artist_name="Ana", title="Un", released="1999-01-02",
            kind="album", tracks=json.dumps([{"r": "t1", "t": "Premier", "d": 1, "a": [["a1", "Ana"]]}]), found=now(),
        )
        page = "/api/album/" + str(ids.entity_uuid("maison", "album", "al1"))
        catalogues._named.clear()
        got = self.client.get(page).get_json()
        self.assertEqual([t["deezer_id"] for t in got["tracks"]], [tid("t1")])
        self.assertEqual(self.client.get("/api/album/" + str(uuid.uuid4())).status_code, 404)
        with mock.patch.object(access, "can", return_value=False):
            self.assertEqual(self.client.get(page).status_code, 404)


class HeardTestCase(FirstPlayCase):
    def stream(self, ref, **headers):
        return self.client.get("/api/stream/" + tid(ref), headers=headers, buffered=False)

    def test_it_is_heard_before_it_is_whole_and_archived_once(self):
        one = self.stream("t1")
        self.assertEqual((one.status_code, one.mimetype), (200, "audio/wav"))
        body = iter(one.response)
        first = next(body)
        self.assertEqual(first, tiny_wav()[: len(first)])
        self.assertFalse(os.path.isfile(self.row("t1").path), "heard while it is still coming")
        # A second listener joins the same download.
        two = self.stream("t1")
        self.source.gate.set()
        self.assertEqual(first + b"".join(body), tiny_wav())
        self.assertEqual(b"".join(two.response), tiny_wav())
        one.close(), two.close()
        self.done("t1")
        self.assertTrue(os.path.isfile(self.row("t1").path))
        self.assertEqual(self.source.calls["open_stream"], 1)
        # From the disk for good, seekable, the source not asked again.
        r = self.client.get("/api/stream/" + tid("t1"), headers={"Range": "bytes=0-9"})
        self.assertEqual((r.status_code, len(r.data)), (206, 10))
        r.close()
        self.assertEqual(self.source.calls["open_stream"], 1)

    def test_the_cover_outlives_the_source(self):
        """Archived with the first title of the album, and asked once for it."""
        self.source.gate.set()
        for ref in ("t1", "t2"):
            self.stream(ref).data
            self.done(ref)
        self.assertEqual(self.source.calls["fetch_cover"], 1)
        self.source.go_down()
        for ref in ("t1", "t2"):
            r = self.client.get("/api/cover/" + tid(ref))
            self.assertEqual((r.status_code, r.data[:2]), (200, b"\xff\xd8"))
            r.close()

    def test_a_listener_who_leaves_stops_nothing(self):
        r = self.stream("t1")
        next(iter(r.response))
        r.close()
        self.done("t1")
        self.assertTrue(os.path.isfile(self.row("t1").path))

    def test_the_background_stands_down_until_the_last_byte(self):
        from neezer.deezer import workload

        r = self.stream("t1")
        body = iter(r.response)
        next(body)
        self.assertTrue(workload.foreground_busy())
        self.source.gate.set()
        list(body)
        r.close()
        self.assertFalse(workload.foreground_busy())

    def test_a_cut_is_a_cut_and_is_not_asked_again_at_once(self):
        self.source.cut = ProviderUnavailable("lost", provider="maison")
        r = self.stream("t1")
        body = iter(r.response)
        next(body)
        self.source.gate.set()
        with self.assertRaises(ProviderUnavailable):
            list(body)
        r.close()
        self.done("t1")
        self.assertFalse(os.path.isfile(self.row("t1").path))
        self.assertIsNone(self.row("t1").unavailable, "a failure is no verdict")
        r = self.stream("t1")
        self.assertEqual((r.status_code, r.headers["X-NS-Error"]), (502, "maison-unreachable"))
        self.assertGreater(int(r.headers["Retry-After"]), 0)
        self.assertEqual(self.source.calls["open_stream"], 1)

    def test_a_source_that_only_fetches_is_heard_once_it_is_there(self):
        self.source.open_stream = _only_fetches
        self.source.gate.set()
        r = self.stream("t1")
        self.assertEqual((r.status_code, r.data), (200, tiny_wav()))
        r.close()
        self.assertEqual(self.source.calls["fetch"], 1)

    def test_gone_is_a_verdict_and_a_refusal_is_not(self):
        self.source.gone.add("t1")
        r = self.stream("t1")
        self.assertEqual(r.status_code, 410)
        self.source.go_down()
        self.assertEqual(self.stream("t2").headers["X-NS-Error"], "maison-unreachable")
        self.assertIsNone(self.row("t2").unavailable)
        ProviderGrant.delete().where(ProviderGrant.provider == "maison").execute()
        access.bump()
        r = self.stream("t2")
        self.assertEqual((r.status_code, r.headers["X-NS-Error"]), (403, "maison-denied"))
        self.app.providers.set_sources(enabled={"maison": False})
        r = self.stream("t2")
        self.assertEqual((r.status_code, r.headers["X-NS-Error"]), (503, "maison-disabled"))

    def test_the_probe_says_the_cause_the_stream_would(self):
        self.client.post("/api/favorite", json={"id": tid("t1")})
        self.app.providers.set_sources(enabled={"maison": False})
        said = self.client.get("/api/track/" + tid("t1") + "/probe")
        self.assertIn("maison-disabled", json.dumps(said.get_json()))

    def test_the_next_title_is_queued_and_never_holds_the_request(self):
        r = self.stream("t2", **{"X-NS-Background": "1"})
        self.assertEqual((r.status_code, r.get_json()["queued"]), (503, True))
        self.assertEqual(self.source.calls["open_stream"], 0, "nobody listens: nothing is streamed")

    def test_a_subsonic_client_hears_it_as_it_comes_too(self):
        archiver.materialize(self.app, tid("t1"))
        r = self.client.get(
            "/rest/stream.view",
            query_string={"u": "alice", "p": "Alic3", "c": "t", "v": "1.16.0", "id": tid("t1")},
            buffered=False,
        )
        self.assertEqual((r.status_code, r.mimetype), (200, "audio/wav"))
        body = iter(r.response)
        first = next(body)
        self.assertFalse(os.path.isfile(self.row("t1").path))
        self.source.gate.set()
        self.assertEqual(first + b"".join(body), tiny_wav())
        r.close()
        self.done("t1")
        self.assertEqual(self.row("t1").play_count, 1)


def _only_fetches(ref, offer):
    raise NotImplementedError


class LetInTestCase(FirstPlayCase):
    """A source just installed is for everybody, once: an admin who closes it
    keeps it closed (``neezer/access.py``)."""

    def test_opened_once_and_never_again(self):
        self.assertEqual(access.grants_of("maison", ""), {"*": ["all"]})
        self.assertIsNotNone(Meta.get_or_none(Meta.key == "acc.anon.maison"))
        access.set_grants("maison", "", "*", [])
        access._booted.clear()  # the next boot
        access.invalidate()
        self.assertEqual(access.grants_of("maison", ""), {})

    def test_what_an_admin_said_before_the_upgrade_is_kept(self):
        Meta.delete().where(Meta.key == "acc.anon.maison").execute()
        access.set_grants("maison", "", "*", [])
        access.set_grants("maison", "", "search", ["all"])
        access._booted.clear()
        access.invalidate()
        self.assertEqual(access.grants_of("maison", ""), {"search": ["all"]})


del FirstPlayCase, ServerCase
if __name__ == "__main__":
    unittest.main()
