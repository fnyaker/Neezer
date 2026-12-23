# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""What each action costs in requests to Deezer, held as a budget.

Everything above the transport is real (``tests/deezer_wire.py``), so a call
added by any layer is seen here. A budget is the exact list of what may leave:
more of one kind, or a new kind, fails. Lower one freely; raise one only with
the reason, in docs/agents/server.md.

``NS_DEEZER_TABLE=1`` prints the measures.
"""

import datetime
import json
import os
import random
import threading
import unittest
from unittest import mock

from deezerpy._throttle import BULK, USER, priority
from deezerpy.errors import QuotaExceeded, is_transport_failure
from neezer import releases
from neezer.db import (
    Album,
    Artist,
    ArtistRelease,
    ArtistWatch,
    Meta,
    PodcastChannel,
    ProviderAccount,
    StarredArtist,
    StarredTrack,
    Track,
    User,
    now,
)
from neezer.deezer import archive, coverstore, explorer, ids, library, onboarding_pool, scheduler
from neezer.deezer.prefetch import DeezerPrefetcher
from neezer.deezer.provider import DeezerProvider, TrackUnavailable
from neezer.managers.user import UserManager
from neezer.providers.deezer import DeezerAdapter

from .deezer_wire import TRACKS, Wire
from .test_detach_a import _AppCase

ALBUM = {"gw.deezer.pageAlbum": 1, "gw.song.getListByAlbum": 1}
PLAYLIST = {"gw.deezer.pagePlaylist": 1, "gw.playlist.getSongs": 1}
SEARCH = {"api.search": 1, "api.search/album": 1, "api.search/artist": 1,
          "api.search/playlist": 1, "api.search/podcast": 1}
#: A title never played: what it is, where it is, the sound, its tempo.
PLAY = {"gw.song.getData": 1, "media.get_url": 1, "cdn.audio": 1, "api.track/N": 1}
NOTHING = {}

WORKERS = ("archive-entity", "archive-play-context", "live-archive", "dz-tempo", "dz-analysis")


class _WireCase(_AppCase):
    def setUp(self):
        super().setUp()
        self.wire = Wire()
        installed = self.wire.installed()
        installed.__enter__()
        self.addCleanup(installed.__exit__, None, None, None)
        for patch in (
            mock.patch("neezer.releases.PAUSE", 0),
            mock.patch("neezer.releases._pause", lambda _stats: None),
            mock.patch("neezer.libraryimport._yield", lambda: None),
            mock.patch("neezer.deezer.onboarding_pool.CALL_PAUSE", 0),
            mock.patch("neezer.deezer.workload.quiet_wait", lambda *_a, **_k: True),
        ):
            patch.start()
            self.addCleanup(patch.stop)
        self.provider = DeezerProvider("a" * 64, self.archive, "FLAC")
        self.app.deezer = self.provider
        self.app.deezer_prefetch = DeezerPrefetcher(self.provider, app=self.app)
        self.app.providers.register(DeezerAdapter(lambda: self.app.deezer))

    def tearDown(self):
        # What this one set off must not ask Deezer in the next one's count.
        self.drain()
        super().tearDown()

    # -- helpers ---------------------------------------------------------------

    def drain(self):
        """Every request an action set off, background ones included."""
        for _ in range(3):
            self.app.deezer_prefetch._queue.join()
            self.app.deezer_prefetch._dl_queue.join()
            for t in threading.enumerate():
                if t.name.startswith(WORKERS):
                    t.join(300)

    def spend(self, name, action, budget):
        """Run ``action`` and hold what left for Deezer to ``budget``."""
        with self.wire.measure() as m:
            out = action()
            if hasattr(out, "get_data"):
                # 503 is "queued, ask again": what a preload gets while it works.
                self.assertIn(out.status_code, (200, 202, 204, 503), name)
                out.get_data()
                out.close()
            self.drain()
        self.report(name, m)
        with self.subTest(name):
            over = {k: (n, budget.get(k, 0)) for k, n in m.labels.items() if n > budget.get(k, 0)}
            self.assertEqual(over, {}, f"{name}: more requests to Deezer than its budget")
        return m

    def report(self, name, m):
        if os.environ.get("NS_DEEZER_TABLE"):
            print(f"TABLE | {name} | {m} | {m.bytes} o", flush=True)

    def together(self, n, action):
        """``n`` threads doing the same thing at the same moment."""
        gate, out = threading.Barrier(n), []
        self.wire.delay = 0.2

        def work():
            gate.wait()
            try:
                out.append(action())
            except Exception as exc:
                out.append(exc)

        threads = [threading.Thread(target=work) for _ in range(n)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(30)
        self.wire.delay = 0.0
        return out

    def get(self, path, **kw):
        return lambda: self.client.get("/api" + path, **kw)

    def post(self, path, **body):
        return lambda: self.client.post("/api" + path, json=body)

    def row(self, sid):
        root = library.get_root_folder(self.archive)
        return library.upsert_track(self.wire.gw_track(sid), root, "FLAC")

    def later(self):
        """Time passes: nothing fetched a moment ago is still held."""
        from deezerpy import _memo

        with mock.patch.object(_memo, "monotonic", lambda: 10.0**12):
            for memo in (self.provider.dz.api.memo, self.provider.dz.gw.memo):
                memo.sweep()
        self.provider._info_memo.clear()

    def login(self):
        self.provider.dz  # the session every action after the first finds open


class ActionBudgetTestCase(_WireCase):
    """What a person does, cold then at once again."""

    def test_the_first_call_signs_in_once(self):
        self.spend("état de la connexion, à froid", self.get("/deezer/status"),
                   {"gw.deezer.getUserData": 1})
        self.spend("état de la connexion, à chaud", self.get("/deezer/status"), NOTHING)

    def test_opening_a_page(self):
        self.login()
        for name, path, cold in (
            ("album", "/album/70001", ALBUM),
            ("artiste", "/artist/700", {"api.artist/N": 1, "api.artist/N/albums": 1}),
            ("titres d'un artiste", "/artist/701/tracks", {"api.artist/N/top": 1}),
            ("playlist", "/playlist/555", PLAYLIST),
            ("recherche", "/search?q=daft", SEARCH),
        ):
            self.spend(f"{name}, à froid", self.get(path), cold)
            self.spend(f"{name}, à chaud", self.get(path), NOTHING)

    def test_typing_then_going_back_to_a_search(self):
        self.login()

        def typing():
            for q in ("daf", "daft p", "daft punk", "daft p", "daft punk"):
                self.get("/search?q=" + q)().get_data()

        self.spend("recherche tapée (3 pauses, 2 retours)", typing,
                   {k: 3 for k in SEARCH})

    def test_the_answers_are_asked_again_after_their_life(self):
        self.login()
        self.get("/album/70001")()
        self.later()
        self.spend("album, après la durée de vie", self.get("/album/70001"), ALBUM)

    def test_what_the_database_answers_costs_nothing(self):
        self.row(7000101)
        for path in ("/me/favorites", "/me/playlists", "/flow", "/recommend", "/releases",
                     "/lyrics/7000101"):
            self.spend(f"{path}", self.get(path), NOTHING)

    def test_playing_an_album(self):
        self.login()
        self.spend("titre jamais écouté", self.get("/stream/7000101"), {**PLAY, "cdn.cover": 1})
        self.spend("le même, archivé", self.get("/stream/7000101"), NOTHING)
        self.spend("le suivant du même album", self.get("/stream/7000102"), PLAY)
        ahead = {"headers": {"X-NS-Background": "1"}}
        self.spend("préchargement du suivant", self.get("/stream/7000103", **ahead), PLAY)
        self.spend("le suivant, préchargé", self.get("/stream/7000103"), NOTHING)

    def test_an_hour_of_listening(self):
        """Fifteen titles of two albums, each preloaded by the one before it."""
        self.login()
        sids = [7000100 + i for i in range(1, 13)] + [7000200 + i for i in range(1, 4)]

        def hour():
            for i, sid in enumerate(sids):
                self.get(f"/stream/{sid}")().get_data()
                self.post("/listen", deezer_id=str(sid), listened=200)()
                for ahead in sids[i + 1 : i + 2]:
                    self.app.deezer_prefetch.download_ids([str(ahead)])
                self.drain()

        self.spend("une heure d'écoute (15 titres, 2 albums)", hour,
                   {**{k: 15 for k in PLAY}, "cdn.cover": 2})
        self.assertEqual(sum(os.path.isfile(t.path) for t in Track.select()), 15)

    def test_liking(self):
        self.login()
        self.spend("j'aime, titre inconnu", self.post("/favorite", deezer_id="7100101"),
                   {**PLAY, "cdn.cover": 1})
        self.spend("j'aime, déjà archivé", self.post("/favorite", deezer_id="7100101"), NOTHING)

    def test_starring_an_album_archives_it_with_one_sleeve(self):
        self.login()
        m = self.spend(
            "album aimé (12 titres archivés)",
            self.post("/favorite/album", deezer_id="72001", title="Album 72001", artist="Artist 720"),
            {**{k: TRACKS for k in PLAY}, "cdn.cover": 1, "gw.song.getListByAlbum": 1,
             "gw.deezer.pageAlbum": 1},
        )
        self.assertEqual(m.labels["cdn.audio"], TRACKS)

    def test_a_sleeve_shown_then_archived(self):
        self.login()
        track = self.row(7300101)
        self.spend("pochette, à froid", self.get(f"/cover/{track.id}"), {"cdn.cover": 1})
        self.spend("pochette, à chaud", self.get(f"/cover/{track.id}"), NOTHING)

    def test_an_album_without_art_says_so_once(self):
        self.login()
        self.wire.no_art = {74001}
        track = self.row(7400101)
        Album.update(cover_md5=None).where(Album.id == track.album_id).execute()

        def look():
            for _ in range(5):
                coverstore.fetch_for(self.provider, "album", Album.get_by_id(track.album_id))
                self.later()  # past the page's own memo: the answer itself is held

        self.spend("album sans pochette, vu 5 fois", look, {"gw.album.getData": 1})

    def test_a_failure_is_never_remembered_as_no_art(self):
        self.login()
        track = self.row(7500101)
        Album.update(cover_md5=None).where(Album.id == track.album_id).execute()
        album = Album.get_by_id(track.album_id)
        self.wire.down = True
        self.assertIsNone(coverstore.fetch_for(self.provider, "album", album))
        self.wire.down = False
        from deezerpy._circuit import breaker

        breaker.reset()
        self.assertTrue(coverstore.fetch_for(self.provider, "album", album))


class TogetherTestCase(_WireCase):
    """Several asking for the same thing at once share one request."""

    def setUp(self):
        super().setUp()
        self.login()

    def held(self, name, n, action, budget):
        with self.wire.measure() as m:
            out = self.together(n, action)
        self.report(name, m)
        self.assertEqual(dict(m.labels), budget, name)
        for r in out:
            self.assertNotIsInstance(r, Exception)
        return out

    def test_one_album_opened_by_six_devices(self):
        out = self.held("6 fois le même album ensemble", 6,
                        lambda: self.provider.get_album_tracks("70001"),
                        {"gw.song.getListByAlbum": 1})
        self.assertEqual({len(r) for r in out}, {TRACKS})
        out[0].clear()  # each caller owns its answer
        self.assertEqual(len(out[1]), TRACKS)
        self.assertEqual(len(self.provider.get_album_tracks("70001")), TRACKS)

    def test_one_sleeve_asked_by_eight(self):
        out = self.held("8 fois la même pochette ensemble", 8,
                        lambda: self.provider.fetch_cover("ab" * 16), {"cdn.cover": 1})
        self.assertEqual(len(set(out)), 1)

    def test_every_open_page_asking_for_the_health(self):
        self.provider._last_check = -1e9
        out = self.held("8 onglets demandent l'état ensemble", 8, self.provider.check_login,
                        {"gw.deezer.getUserData": 1})
        self.assertTrue(all(r["ok"] for r in out))

    def test_a_heart_during_the_first_play_is_the_same_download(self):
        """The live stream IS the archive: the background job waits for it."""
        track = self.row(7600101)
        opened, joined = threading.Event(), threading.Event()
        real = self.provider.iter_decrypted

        def slow(*a, **kw):
            opened.set()
            joined.wait(10)
            yield from real(*a, **kw)

        def heart():
            archive.ensure_archived(self.provider, Track.get_by_id(track.id))

        with self.wire.measure() as m, mock.patch.object(self.provider, "iter_decrypted", slow):
            _mime, body = archive.open_live_stream(self.provider, track)
            listener = threading.Thread(target=lambda: b"".join(body))
            listener.start()
            self.assertTrue(opened.wait(10))
            liker = threading.Thread(target=heart)
            liker.start()
            liker.join(0.5)  # give it the time to start its own download, if it would
            joined.set()
            liker.join(30)
            listener.join(30)
            self.drain()
        self.report("cœur pendant la première écoute", m)
        self.assertEqual(m.labels["cdn.audio"], 1)
        self.assertTrue(os.path.isfile(track.path))

    def test_a_tap_never_waits_on_a_background_read(self):
        """A caller joins a request only of its own lane or a more urgent one."""
        started, release = threading.Event(), threading.Event()
        memo, asked = self.provider.dz.api.memo, []

        def slow():
            asked.append("bulk")
            started.set()
            release.wait(10)
            return {"data": []}

        def background():
            with priority(BULK):
                memo.read("k", 60, slow)

        t = threading.Thread(target=background)
        t.start()
        self.assertTrue(started.wait(10))
        with priority(USER):
            memo.read("k", 60, lambda: asked.append("user") or {"data": []})
        release.set()
        t.join(10)
        self.assertEqual(asked, ["bulk", "user"])

    def test_a_failure_is_shared_once_and_forgotten(self):
        memo, tries = self.provider.dz.api.memo, []

        def fails():
            tries.append(1)
            raise QuotaExceeded("4")

        for _ in range(2):
            with self.assertRaises(QuotaExceeded):
                memo.read("k", 60, fails)
        self.assertEqual(len(tries), 2)


class TroubleTestCase(_WireCase):
    """Deezer down, over quota, or refusing the credential: no storm."""

    def watch(self, n):
        for i in range(n):
            artist = Artist.create(id=ids.artist_uuid(str(800 + i)), name=f"Artist {800 + i}",
                                   deezer_id=str(800 + i))
            StarredArtist.create(user=User.get(User.name == "alice"), starred=artist, date=now())

    def test_a_dead_track(self):
        self.login()
        self.wire.dead_tracks = {7700101}
        track = self.row(7700101)

        def play():
            with self.assertRaises(TrackUnavailable):
                self.provider.resolve(track.deezer_id)

        self.spend("titre sans source, 1re fois", play,
                   {"gw.song.getData": 2, "media.get_url": 6, "gw.deezer.getUserData": 1})
        self.spend("titre sans source, juste après", play, {"gw.song.getData": 1, "media.get_url": 3})

    def test_over_quota_the_watch_stops(self):
        self.login()
        self.watch(30)
        self.wire.quota = True
        self.spend("sorties, quota dépassé (30 artistes)",
                   lambda: releases.run_once(self.app, stats={"pause": 0}), {"api.artist/N/related": 5})
        self.assertEqual(ArtistWatch.select().where(ArtistWatch.checked.is_null(False)).count(), 0)
        self.assertTrue(is_transport_failure(QuotaExceeded("4")))

    def test_deezer_down(self):
        self.login()
        self.watch(30)
        self.wire.down = True

        def day():
            for _ in range(4):
                releases.run_once(self.app, stats={"pause": 0})
                for path in ("/album/70001", "/search?q=a", "/artist/700", "/deezer/status"):
                    self.client.get("/api" + path).get_data()

        with self.wire.measure() as m:
            day()
        self.report("Deezer injoignable : 4 passages et 16 pages", m)
        self.assertLessEqual(m.total, 12)

    def test_a_refused_credential(self):
        self.wire.arl_dead = True
        self.watch(30)

        def day():
            for _ in range(4):
                releases.run_once(self.app, stats={"pause": 0})
                self.client.get("/api/deezer/status").get_data()
                self.client.get("/api/album/70001").get_data()

        self.spend("ARL expiré : 4 passages et 8 pages", day, {"gw.deezer.getUserData": 1})


class BackgroundBudgetTestCase(_WireCase):
    """The jobs that run with nobody in front of the app."""

    FAVOURITES, HEARD = 10, 30

    def household(self, people):
        """``people`` accounts, each following 10 artists and listening to 30."""
        heard = {}
        for p in range(people):
            user = User.get(User.name == "alice") if p == 0 else UserManager.add(f"user{p}", "Zx9-corbeau-lune")
            mine = []
            for i in range(self.FAVOURITES + self.HEARD):
                ref = str(800 + p * 100 + i)
                artist = Artist.create(id=ids.artist_uuid(ref), name=f"Artist {ref}", deezer_id=ref)
                if i < self.FAVOURITES:
                    StarredArtist.create(user=user, starred=artist, date=now())
                else:
                    mine.append(artist.id)
            heard[user.id] = mine
        patch = mock.patch("neezer.listening.top_artists", lambda user, n, today=None: heard[user.id][:n])
        patch.start()
        self.addCleanup(patch.stop)

    def idle_day(self, start):
        """One day of the releases watch (looked at every hour) and the nightly sync."""
        clock = [start]
        with mock.patch("neezer.releases.now", lambda: clock[0]), \
                mock.patch("neezer.openartists.extend", lambda *_a, **_k: None):
            for _ in range(24):
                releases.run_once(self.app, stats={"pause": 0})
                self.later()
                clock[0] += datetime.timedelta(hours=1)
        self.provider._last_check = -1e9
        self.app.config["DEEZER"]["sync_user"] = "alice"
        scheduler._run_sync(self.app)
        return clock[0]

    def one_day(self, people, budget):
        self.login()
        self.household(people)
        with self.wire.measure() as m:
            at = self.idle_day(now())
        self.report(f"serveur au repos, 1er jour, {people} compte(s)", m)
        while ArtistRelease.select().where(ArtistRelease.tracks.is_null(True)).exists():
            at = self.idle_day(at)
        self.spend(f"serveur au repos, un jour ordinaire, {people} compte(s)",
                   lambda: self.idle_day(at), budget)

    def test_an_idle_day_with_one_account(self):
        self.one_day(1, {"api.artist/N/albums": 240, "gw.deezer.getUserData": 1})

    def test_an_idle_day_with_five_accounts(self):
        self.one_day(5, {"api.artist/N/albums": 1040, "gw.deezer.getUserData": 1})

    def test_the_titles_of_a_new_release_are_one_call(self):
        self.login()
        for i in range(20):
            ArtistRelease.create(provider="deezer", ref=str(90001 + i), artist_ref="900",
                                 artist_name="Artist 900", title=f"R{i}", released=now().date().isoformat(),
                                 kind="album")
        provider = self.app.providers.get("deezer")
        self.spend("titres de 20 sorties", lambda: releases._fill_tracklists(provider, "2000", {}),
                   {"gw.song.getListByAlbum": 20})
        rows = [json.loads(r.tracks) for r in ArtistRelease.select()]
        self.assertEqual({len(r) for r in rows}, {TRACKS})

    def test_the_nightly_sync(self):
        self.login()
        user = User.get(User.name == "alice")
        for i in range(3):
            self.app.config["DEEZER"]["sync_user"] = "alice"
            PodcastChannel.create(user=user, url=f"https://pod.example/{i}", title=f"Show {i}",
                                  deezer_id=str(300 + i))
        self.provider._last_check = -1e9
        self.spend("synchro du matin, 3 podcasts", lambda: scheduler._run_sync(self.app),
                   {"gw.deezer.getUserData": 1, "gw.deezer.pageShow": 3})

    def test_a_dead_favourite_every_night(self):
        self.login()
        user = User.get(User.name == "alice")
        self.app.config["DEEZER"]["sync_user"] = "alice"
        self.wire.dead_tracks = {7800101, 7800102, 7800103}
        for sid in self.wire.dead_tracks:
            StarredTrack.create(user=user, starred=self.row(sid), date=now())
        budget = {"gw.song.getData": 4, "media.get_url": 12, "gw.deezer.getUserData": 1}
        self.spend("balayage, 3 favoris sans source, 1re nuit",
                   lambda: scheduler._run_sync(self.app), budget)
        self.provider._last_relogin = -1e9
        self.later()
        self.spend("balayage, 3 favoris sans source, nuit suivante",
                   lambda: scheduler._run_sync(self.app), budget)

    def test_the_daily_account_import(self):
        from neezer import libraryimport as li

        self.login()
        self.wire.favourites = {"tracks": [7000101, 7000201], "albums": [70003], "artists": [700],
                                "playlists": [555]}
        alice = User.get(User.name == "alice")
        row, _new = ProviderAccount.get_or_create(
            provider="deezer", user=alice, defaults={"mode": "server", "status": "ok"})
        with mock.patch("neezer.libraryimport._mirrored_before", lambda *_a: False):
            with self.wire.measure() as m:
                li.run(self.app, row.id)
                self.drain()
            self.report("import du compte, 1re fois", m)
            self.later()
            self.spend("import du compte, rien de neuf", lambda: li.run(self.app, row.id),
                       {"gw.song.getFavoriteIds": 1, "gw.deezer.pageProfile": 3})

    def test_the_explorer_batch(self):
        self.login()

        class Free:
            reason = None

            def wait(self):
                return True

            def spent(self, _s):
                return None

        with mock.patch.object(explorer, "pick_targets", lambda n, rng: ["rock", "jazz"][:n]), \
                mock.patch("neezer.deezer.analysis.analyze_file", lambda _p: {"bpm": 120}), \
                mock.patch.object(explorer, "verify", lambda *_a, **_k: (False, "rock", 0.1)):
            self.spend("explorateur, un passage",
                       lambda: explorer.explore_once(self.provider, Free(), rng=random.Random(1),
                                                     pause=lambda _s: None),
                       {"api.search/playlist": 2, "api.playlist/N/tracks": 2,
                        "cdn.preview": 6})

    def test_the_onboarding_pool(self):
        self.login()
        n = len(onboarding_pool.COUNTRIES)
        self.spend("réserve d'artistes de l'accueil",
                   lambda: onboarding_pool.build_deezer(self.provider.dz.api),
                   {"api.genre": 1, "api.chart/N/artists": 1, "api.playlist/N/tracks": n,
                    "api.editorial/N/charts": onboarding_pool.MAX_GENRE_CHARTS})


if __name__ == "__main__":
    unittest.main()
