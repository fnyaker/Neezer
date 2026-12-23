# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Offline tests for the Deezer-backed podcast support.

Covers the library upsert helpers, episode archiving, the podcast sync, and the
Subsonic ``/rest`` podcast endpoints (getPodcasts / getNewestPodcasts /
createPodcastChannel / delete* / downloadPodcastEpisode + episode streaming),
all with a mock Deezer provider — no network.
"""

import os
from datetime import timedelta
import shutil
import tempfile
import threading
import time
import types
import unittest
from pathlib import Path

from neezer import downloads
from neezer.config import DefaultConfig
from neezer.db import PodcastChannel, PodcastEpisode, User, release_database
from neezer.deezer import archive, ids, library
from neezer.managers.user import UserManager
from neezer.web import create_application

from .testbase import TestBase
from .api.apitestbase import ApiTestBase


def show_data(show_id="1002156761", name="Test Podcast"):
    return {
        "SHOW_ID": show_id,
        "SHOW_NAME": name,
        "SHOW_DESCRIPTION": "A test podcast description.",
        "SHOW_ART_MD5": "showmd5",
        "SHOW_IS_DIRECT_STREAM": "1",
    }


def episode_obj(eid, title="Episode", ts=1782660730, url="https://host.example/ep.mp3"):
    return {
        "EPISODE_ID": str(eid),
        "EPISODE_TITLE": title,
        "EPISODE_DESCRIPTION": "Episode description.",
        "DURATION": 120,
        "EPISODE_DIRECT_STREAM_URL": url,
        "EPISODE_IMAGE_MD5": "epmd5",
        "EPISODE_PUBLISHED_TS": ts,
        "AVAILABLE": True,
        "SHOW_ID": "1002156761",
        "SHOW_NAME": "Test Podcast",
        "SHOW_ART_MD5": "showmd5",
    }


class MockPublicApi:
    def __init__(self, episode_to_show, search_results=None):
        self._episode_to_show = episode_to_show
        self._search_results = search_results or []

    def get_episode(self, episode_id):
        return {"podcast": {"id": self._episode_to_show.get(str(episode_id))}}

    def search_podcast(self, query, limit=25):
        return {"data": self._search_results[:limit]}

    # The combined /api/search also probes these; the mock only cares about
    # podcasts, so the rest come back empty.
    def search(self, query, limit=25):
        return {"data": []}

    def search_album(self, query, limit=25):
        return {"data": []}

    def search_artist(self, query, limit=25):
        return {"data": []}

    def search_playlist(self, query, limit=25):
        return {"data": []}


class MockProvider:
    """Enough of DeezerProvider for the podcast code paths, fully offline."""

    def __init__(self, archive_dir, shows, favorite_show_ids=None, search_results=None):
        self.archive_dir = archive_dir
        self.default_quality = "MP3_128"
        # shows: {show_id: (data_dict, [episode_objs])}
        self.shows = {str(k): v for k, v in shows.items()}
        self.favorite_show_ids = [str(s) for s in (favorite_show_ids or [])]
        self.downloaded = []
        self.streamed = []
        self._locks = {}
        episode_to_show = {
            e["EPISODE_ID"]: sid
            for sid, (_d, eps) in self.shows.items()
            for e in eps
        }
        self.dz = types.SimpleNamespace(
            api=MockPublicApi(episode_to_show, search_results)
        )

    def search_podcasts(self, query, limit=25):
        return self.dz.api.search_podcast(query, limit=limit)["data"]

    def get_show_page(self, show_id, nb=40, start=0):
        data, eps = self.shows[str(show_id)]
        return {
            "DATA": data,
            "FAVORITE_STATUS": True,
            "EPISODES": {
                "data": eps[start : start + nb],
                "total": len(eps),
                "count": len(eps),
            },
        }

    def get_show_episodes(self, show_id):
        return list(self.shows[str(show_id)][1])

    def track_lock(self, key):
        return self._locks.setdefault(key, threading.Lock())

    def resolve_episode(self, episode):
        if not episode.stream_url:
            raise RuntimeError("no stream url")
        return episode.stream_url

    def iter_episode(self, url):
        self.streamed.append(url)
        yield b"ID3"
        yield b"fakeaudio" * 200

    def download_episode_to(self, url, dest):
        dest = Path(dest)
        dest.parent.mkdir(parents=True, exist_ok=True)
        with open(dest, "wb") as fh:
            for chunk in self.iter_episode(url):
                fh.write(chunk)
        self.downloaded.append((url, str(dest)))


# -- library / archive / importer (no Flask) -----------------------------


class PodcastLibraryTestCase(TestBase):
    def setUp(self):
        super().setUp()
        self.archive_dir = tempfile.mkdtemp()
        self.user = User.get(name="alice")

    def tearDown(self):
        shutil.rmtree(self.archive_dir, ignore_errors=True)
        super().tearDown()

    def test_ids_deterministic_and_distinct(self):
        self.assertEqual(ids.show_uuid("5"), ids.show_uuid("5"))
        self.assertNotEqual(ids.show_uuid("5"), ids.episode_uuid("5"))
        self.assertNotEqual(ids.show_uuid("5"), ids.show_uuid("6"))

    def test_upsert_channel_and_episode(self):
        channel = library.upsert_channel(self.user, library.normalize_show(show_data()))
        self.assertEqual(channel.id, ids.show_uuid("1002156761"))
        self.assertEqual(channel.deezer_id, "1002156761")
        self.assertEqual(channel.title, "Test Podcast")
        self.assertEqual(channel.cover_art_md5, "showmd5")
        self.assertTrue(channel.url.endswith("/show/1002156761"))

        ep = library.upsert_episode(
            channel, library.normalize_episode(episode_obj("897955951"))
        )
        self.assertEqual(ep.id, ids.episode_uuid("897955951"))
        self.assertEqual(ep.deezer_id, "897955951")
        self.assertEqual(ep.status, "new")
        self.assertIsNone(ep.path)
        self.assertEqual(ep.stream_url, "https://host.example/ep.mp3")
        self.assertIsNotNone(ep.publish_date)

        # Idempotent: re-upsert refreshes metadata, no duplicate row.
        ep2 = library.upsert_episode(
            channel,
            library.normalize_episode(episode_obj("897955951", title="Renamed")),
        )
        self.assertEqual(ep2.id, ep.id)
        self.assertEqual(ep2.title, "Renamed")
        self.assertEqual(PodcastEpisode.select().count(), 1)

    def test_import_show_paginates_episodes(self):
        eps = [episode_obj(i, f"Ep {i}") for i in range(1, 6)]
        provider = MockProvider(self.archive_dir, {"1002156761": (show_data(), eps)})
        channel = archive.import_show(provider, self.user, "1002156761")
        self.assertEqual(channel.episodes.count(), 5)

    def test_ensure_episode_archived(self):
        provider = MockProvider(
            self.archive_dir,
            {"1002156761": (show_data(), [episode_obj("897955951")])},
        )
        archive.import_show(provider, self.user, "1002156761")
        episode = PodcastEpisode[ids.episode_uuid("897955951")]

        archive.ensure_episode_archived(provider, episode)
        episode = PodcastEpisode[episode.id]
        self.assertEqual(episode.status, "completed")
        self.assertTrue(episode.path.endswith(".mp3"))
        self.assertTrue(os.path.isfile(episode.path))
        self.assertIn("Podcasts", episode.path)
        self.assertGreater(episode.bitrate, 0)
        self.assertEqual(len(provider.downloaded), 1)

        # Idempotent: already on disk, no second download.
        archive.ensure_episode_archived(provider, episode)
        self.assertEqual(len(provider.downloaded), 1)

    def test_ensure_episode_archived_marks_error(self):
        provider = MockProvider(
            self.archive_dir,
            {"1002156761": (show_data(), [episode_obj("897955951", url=None)])},
        )
        # url=None -> resolve_episode raises; stream_url stored as None.
        archive.import_show(provider, self.user, "1002156761")
        episode = PodcastEpisode[ids.episode_uuid("897955951")]
        with self.assertRaises(Exception):
            archive.ensure_episode_archived(provider, episode)
        episode = PodcastEpisode[episode.id]
        self.assertEqual(episode.status, "error")

    def test_sync_podcasts_refreshes_known_channels(self):
        from neezer.deezer.importer import DeezerImporter

        # Pre-existing subscription (channel row), no episodes yet.
        library.upsert_channel(self.user, library.normalize_show(show_data()))
        eps = [episode_obj(i, f"Ep {i}") for i in range(1, 4)]
        provider = MockProvider(self.archive_dir, {"1002156761": (show_data(), eps)})

        importer = DeezerImporter(provider, "alice")
        n = importer.sync_podcasts(episode_limit=30)
        self.assertEqual(n, 1)
        self.assertEqual(
            PodcastChannel[ids.show_uuid("1002156761")].episodes.count(), 3
        )

    def test_sync_podcasts_never_reads_the_deezer_account(self):
        # A show favorited on Deezer (no local row yet) is NOT imported: the
        # refresh only follows the local subscriptions.
        from neezer.deezer.importer import DeezerImporter

        eps = [episode_obj(i, f"Ep {i}") for i in range(1, 3)]
        provider = MockProvider(
            self.archive_dir,
            {"1002156761": (show_data(), eps)},
            favorite_show_ids=["1002156761"],
        )
        self.assertEqual(PodcastChannel.select().count(), 0)
        importer = DeezerImporter(provider, "alice")
        n = importer.sync_podcasts(episode_limit=30)
        self.assertEqual(n, 0)
        self.assertEqual(PodcastChannel.select().count(), 0)
        self.assertEqual(PodcastEpisode.select().count(), 0)

    def test_parse_deezer_ref_show_and_episode(self):
        self.assertEqual(
            archive.parse_deezer_ref("https://www.deezer.com/en/show/123"),
            ("show", "123"),
        )
        self.assertEqual(
            archive.parse_deezer_ref("episode 456"), ("episode", "456")
        )


# -- Subsonic /rest endpoints --------------------------------------------


class PodcastApiTestCase(ApiTestBase):
    def setUp(self):
        # Validate against the 1.16.0 schema which defines the podcast types.
        super().setUp(apiVersion="1.16.0")
        self.archive_dir = tempfile.mkdtemp()
        eps = [episode_obj(i, f"Ep {i}", ts=1782660730 + i) for i in range(1, 4)]
        self.provider = MockProvider(
            self.archive_dir, {"1002156761": (show_data(), eps)}
        )
        app = self.client.application
        app.deezer = self.provider
        app.config["DEEZER"] = dict(app.config["DEEZER"])
        app.config["DEEZER"].update(
            {"sync_user": "alice", "podcast_episodes": 30}
        )

    def tearDown(self):
        shutil.rmtree(self.archive_dir, ignore_errors=True)
        super().tearDown()

    def _create_channel(self):
        self._make_request(
            "createPodcastChannel",
            {"url": "https://www.deezer.com/show/1002156761"},
        )

    def _download(self, eid):
        """Ask for an episode, then wait for the worker that archives it."""

        self._make_request("downloadPodcastEpisode", {"id": eid})
        self.assertTrue(downloads.of(self.client.application).wait(30), "the episode download never ended")

    def _refresh(self):
        """Press the client's refresh button, then wait for its worker."""
        from neezer.api import podcast

        self._make_request("refreshPodcasts")
        self.assertTrue(podcast.wait_refresh(30), "the podcast refresh never ended")

    def test_create_and_get_podcasts(self):
        self._create_channel()

        _, child = self._make_request("getPodcasts", tag="podcasts")
        channels = self._xpath(child, "./channel")
        self.assertEqual(len(channels), 1)
        self.assertEqual(channels[0].get("title"), "Test Podcast")
        self.assertEqual(channels[0].get("status"), "completed")
        episodes = self._xpath(channels[0], "./episode")
        self.assertEqual(len(episodes), 3)
        self.assertEqual(episodes[0].get("status"), "new")
        self.assertEqual(episodes[0].get("channelId"), str(ids.show_uuid("1002156761")))

    def test_get_podcasts_without_episodes(self):
        self._create_channel()
        _, child = self._make_request(
            "getPodcasts", {"includeEpisodes": "false"}, tag="podcasts"
        )
        channel = self._xpath(child, "./channel")[0]
        self.assertEqual(len(self._xpath(channel, "./episode")), 0)

    def test_get_newest_podcasts(self):
        self._create_channel()
        _, child = self._make_request(
            "getNewestPodcasts", {"count": "2"}, tag="newestPodcasts"
        )
        episodes = self._xpath(child, "./episode")
        self.assertEqual(len(episodes), 2)
        # Newest first (highest publish ts = Ep 3).
        self.assertEqual(episodes[0].get("title"), "Ep 3")

    def test_create_requires_admin(self):
        self._make_request(
            "createPodcastChannel",
            {"u": "bob", "p": "B0b", "url": "https://www.deezer.com/show/1002156761"},
            error=50,
        )

    def test_download_and_stream_episode(self):
        self._create_channel()
        eid = str(ids.episode_uuid("1"))

        # Trigger the server-side archive (on its worker, never in the request).
        self._download(eid)
        episode = PodcastEpisode[ids.episode_uuid("1")]
        self.assertEqual(episode.status, "completed")
        self.assertTrue(os.path.isfile(episode.path))

        # Stream returns the archived bytes.
        rv = self.client.get(
            "/rest/stream.view",
            query_string={
                "u": "alice",
                "p": "Alic3",
                "c": "tests",
                "v": self.apiVersion,
                "id": eid,
            },
        )
        self.assertEqual(rv.status_code, 200)
        self.assertTrue(rv.data.startswith(b"ID3"))

    def test_stream_archives_on_first_play(self):
        self._create_channel()
        eid = str(ids.episode_uuid("2"))
        episode = PodcastEpisode[ids.episode_uuid("2")]
        self.assertIsNone(episode.path)

        rv = self.client.get(
            "/rest/stream.view",
            query_string={
                "u": "alice",
                "p": "Alic3",
                "c": "tests",
                "v": self.apiVersion,
                "id": eid,
            },
        )
        self.assertEqual(rv.status_code, 200)
        episode = PodcastEpisode[ids.episode_uuid("2")]
        self.assertEqual(episode.status, "completed")

    def test_deleting_never_destroys_an_archived_episode(self):
        """An archived episode is the copy that survives the show leaving
        Deezer, so neither endpoint may delete it. `deletePodcastEpisode`
        reports success without touching the file, and unsubscribing keeps the
        channel — flagged unsubscribed — with all its audio."""
        self._create_channel()
        eid = str(ids.episode_uuid("1"))
        self._download(eid)
        path = PodcastEpisode[ids.episode_uuid("1")].path
        self.assertTrue(os.path.isfile(path))

        self._make_request("deletePodcastEpisode", {"id": eid})
        episode = PodcastEpisode[ids.episode_uuid("1")]
        self.assertEqual(episode.path, path)
        self.assertTrue(os.path.isfile(path))

        cid = str(ids.show_uuid("1002156761"))
        self._make_request("deletePodcastChannel", {"id": cid}, skip_post=True)
        # The Deezer subscription is dropped…
        # …but nothing of ours is.
        channel = PodcastChannel[ids.show_uuid("1002156761")]
        self.assertFalse(channel.subscribed)
        self.assertEqual(PodcastEpisode.select().count(), 3)
        self.assertTrue(os.path.isfile(path))

    def test_a_show_that_leaves_deezer_becomes_a_local_podcast(self):
        """The whole show delisted — not one episode. Everything archived must
        stay listed, playable and complete, served from disk, and the sync must
        stop pestering Deezer about it."""
        from neezer.deezer.importer import DeezerImporter
        from neezer.deezer.provider import ShowUnavailable

        self._create_channel()
        eid = str(ids.episode_uuid("1"))
        self._download(eid)
        path = PodcastEpisode[ids.episode_uuid("1")].path
        self.assertTrue(os.path.isfile(path))

        # Deezer now answers "no such show" for everything about it.
        def gone(show_id, nb=40, start=0):
            raise ShowUnavailable("no such show")

        self.provider.get_show_page = gone
        self.provider.get_show_episodes = gone
        self.provider.favorite_show_ids = []

        importer = DeezerImporter(self.provider, "alice")
        importer.sync_podcasts(episode_limit=30)

        channel = PodcastChannel[ids.show_uuid("1002156761")]
        self.assertIsNotNone(channel.gone)
        # Nothing was destroyed: the episodes and the audio are all still there.
        self.assertEqual(PodcastEpisode.select().count(), 3)
        self.assertTrue(os.path.isfile(path))

        # A second sync leaves it alone rather than asking Deezer again.
        asked = []
        self.provider.get_show_page = lambda *a, **k: asked.append(a) or gone(*a, **k)
        importer.sync_podcasts(episode_limit=30)
        self.assertEqual(asked, [])

        # And it still plays, straight from the archive.
        rv = self.client.get(
            "/rest/stream.view",
            query_string={
                "u": "alice", "p": "Alic3", "c": "tests",
                "v": self.apiVersion, "id": eid,
            },
        )
        self.assertEqual(rv.status_code, 200)

    def test_a_show_that_comes_back_is_no_longer_local(self):
        from neezer.deezer.importer import DeezerImporter
        from neezer.db import now

        self._create_channel()
        channel = PodcastChannel[ids.show_uuid("1002156761")]
        channel.gone = now()
        channel.save()

        # The verdict is stale, so the sync re-tests it — and Deezer answers.
        channel.gone = now() - timedelta(days=30)
        channel.save()
        DeezerImporter(self.provider, "alice").sync_podcasts(episode_limit=30)
        self.assertIsNone(PodcastChannel[ids.show_uuid("1002156761")].gone)

    def test_unsubscribing_removes_a_show_with_nothing_archived(self):
        """Nothing on disk means nothing to protect: the row goes, as before."""
        self._create_channel()
        cid = str(ids.show_uuid("1002156761"))
        self._make_request("deletePodcastChannel", {"id": cid}, skip_post=True)
        self.assertEqual(PodcastChannel.select().count(), 0)
        self.assertEqual(PodcastEpisode.select().count(), 0)

    def test_refresh_podcasts(self):
        self._create_channel()
        # Drop episodes so a refresh visibly re-imports them.
        PodcastEpisode.delete().execute()
        self.assertEqual(PodcastEpisode.select().count(), 0)
        self._refresh()
        self.assertEqual(PodcastEpisode.select().count(), 3)


class SlowShowProvider(MockProvider):
    """Every show page costs ``delay`` seconds and is recorded."""

    def __init__(self, archive_dir, shows, delay=0.3):
        super().__init__(archive_dir, shows)
        self.delay = delay
        self.pages = []
        self.askers = set()  # the threads that asked

    def get_show_page(self, show_id, nb=40, start=0):
        self.pages.append(str(show_id))
        self.askers.add(threading.get_ident())
        time.sleep(self.delay)
        return super().get_show_page(show_id, nb=nb, start=start)


class GatedEpisodeProvider(MockProvider):
    """``iter_episode`` hands its chunks only once the test opens the gate."""

    def __init__(self, archive_dir, shows):
        super().__init__(archive_dir, shows)
        self.gate = threading.Event()
        self.started = threading.Event()
        self.expired = False
        self.downloads = 0

    def download_episode_to(self, url, dest):
        self.downloads += 1
        super().download_episode_to(url, dest)

    def iter_episode(self, url):
        self.started.set()
        if not self.gate.wait(30):
            self.expired = True
            raise RuntimeError("the test never opened the episode gate")
        for _ in range(4):
            yield b"ID3" + b"x" * (2 << 20)


class PodcastBackgroundTestCase(PodcastApiTestCase):
    """No Subsonic podcast call does the provider's work in the request thread."""

    def test_refresh_podcasts_answers_before_asking_deezer(self):
        from neezer.api import podcast

        shows = {"1002156761": (show_data(), [episode_obj(i, f"Ep {i}") for i in (1, 2, 3)])}
        for n in range(2, 6):
            sid = str(1002156760 + n)
            shows[sid] = (
                show_data(sid, f"Show {n}"),
                [episode_obj(1000 + n, f"Ep {n}", ts=1782660730 + n)],
            )
        provider = SlowShowProvider(self.archive_dir, shows)
        self.client.application.deezer = provider
        for sid in shows:
            self._make_request(
                "createPodcastChannel", {"url": f"https://www.deezer.com/show/{sid}"}
            )
        provider.pages.clear()
        provider.askers.clear()

        self._make_request("refreshPodcasts")  # a GET and a POST, as clients do
        # The worker is the one asking, and it is still asking: 5 shows > 1.5 s.
        self.assertIsNotNone(podcast.refresh_thread())
        self.assertFalse(podcast.wait_refresh(0.01))
        # A second press while it runs starts nothing: 5 pages, not 10.
        self._make_request("refreshPodcasts")
        self.assertTrue(podcast.wait_refresh(30), "the refresh worker never ended")
        self.assertEqual(len(provider.pages), 5)
        # The test client answers in this very thread: a request that asked
        # Deezer for one show itself would be in there.
        self.assertNotIn(threading.get_ident(), provider.askers)

    def test_download_podcast_episode_answers_before_the_body_is_fetched(self):

        eps = [episode_obj(i, f"Ep {i}") for i in (1, 2, 3)]
        provider = GatedEpisodeProvider(
            self.archive_dir, {"1002156761": (show_data(), eps)}
        )
        self.client.application.deezer = provider
        self.addCleanup(provider.gate.set)
        self.addCleanup(downloads.of(self.client.application).wait, 30)
        self._create_channel()
        eid = str(ids.episode_uuid("1"))

        self._make_request("downloadPodcastEpisode", {"id": eid})
        # Answered with the gate still shut: a request that waited on the body
        # would have run into the gate's 30 s and failed the episode.
        self.assertFalse(provider.expired, "the request waited on the episode body")
        self.assertTrue(provider.started.wait(10), "the download worker never started")
        # The second press is the same episode, already in flight: nothing queued.
        self._make_request("downloadPodcastEpisode", {"id": eid})
        self.assertEqual(downloads.of(self.client.application).refs("episode"), {eid})
        self.assertEqual(provider.downloads, 1)
        self.assertNotEqual(PodcastEpisode[ids.episode_uuid("1")].status, "completed")

        provider.gate.set()
        self.assertTrue(downloads.of(self.client.application).wait(30), "the episode download never ended")
        episode = PodcastEpisode[ids.episode_uuid("1")]
        self.assertEqual(episode.status, "completed")
        self.assertTrue(os.path.isfile(episode.path))
        self.assertEqual(provider.downloads, 1)


# -- web UI /api endpoints ------------------------------------------------


class PodcastWebUITestCase(unittest.TestCase):
    def setUp(self):
        self.__db = tempfile.mkstemp()
        self.__dir = tempfile.mkdtemp()
        self.archive = tempfile.mkdtemp()
        db_path = self.__db[1]
        cache = self.__dir
        archive = self.archive

        class Config(DefaultConfig):
            TESTING = True

            def __init__(self):
                super().__init__()
                self.BASE = dict(self.BASE, database_uri="sqlite:///" + db_path)
                self.WEBAPP = dict(
                    self.WEBAPP, cache_dir=cache, mount_webui=True, mount_api=True
                )
                self.DEEZER = dict(getattr(self, "DEEZER", {}), archive_dir=archive)

        self.app = create_application(Config())
        UserManager.add("alice", "Alic3", admin=True)
        # The archiving rules are cached per process: a rule another test
        # saved must not leak into this one.
        from neezer.deezer import rules

        rules.invalidate()
        self.addCleanup(rules.invalidate)

        eps = [episode_obj(i, f"Ep {i}", ts=1782660730 + i) for i in range(1, 4)]
        self.provider = MockProvider(self.archive, {"1002156761": (show_data(), eps)})
        self.app.deezer = self.provider
        self.app.config["DEEZER"] = dict(self.app.config["DEEZER"])
        self.app.config["DEEZER"].update(
            {"sync_user": "alice", "podcast_episodes": 30}
        )
        self.client = self.app.test_client()

    def tearDown(self):
        release_database()
        shutil.rmtree(self.__dir, ignore_errors=True)
        shutil.rmtree(self.archive, ignore_errors=True)
        os.close(self.__db[0])
        os.remove(self.__db[1])

    def _login(self):
        return self.client.post(
            "/api/login", json={"username": "alice", "password": "Alic3"}
        )

    def _subscribe(self):
        return self.client.post(
            "/api/podcasts", json={"url": "https://www.deezer.com/show/1002156761"}
        )

    def test_requires_login(self):
        self.assertEqual(self.client.get("/api/podcasts").status_code, 401)

    def test_an_episode_url_does_not_turn_an_outage_into_a_verdict(self):
        import requests

        self._login()
        self.provider.dz.api.get_episode = lambda _id: (_ for _ in ()).throw(
            requests.Timeout("down")
        )
        rv = self.client.post(
            "/api/podcasts", json={"url": "https://www.deezer.com/episode/123"}
        )
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(rv.headers.get("X-NS-Error"), "deezer-unreachable")
        self.assertEqual(PodcastChannel.select().count(), 0)

    def test_subscribe_list_and_get(self):
        self._login()
        rv = self._subscribe()
        self.assertEqual(rv.status_code, 200)
        body = rv.get_json()
        self.assertEqual(body["title"], "Test Podcast")
        self.assertEqual(len(body["episodes"]), 3)

        lst = self.client.get("/api/podcasts").get_json()["podcasts"]
        self.assertEqual(len(lst), 1)
        self.assertEqual(lst[0]["episode_count"], 3)

        cid = str(ids.show_uuid("1002156761"))
        detail = self.client.get("/api/podcast/" + cid).get_json()
        self.assertEqual(len(detail["episodes"]), 3)
        # Episodes are playable "tracks": their stream id is the episode UUID.
        ep = detail["episodes"][0]
        self.assertTrue(ep["podcast"])
        self.assertEqual(ep["deezer_id"], str(ids.episode_uuid("3")))

    def test_subscribing_archives_every_episode(self):
        """Subscribing is the event. Waiting for someone to press play on each
        episode would mean the back catalogue is only ever as safe as Deezer."""

        class Prefetch:
            def __init__(self):
                self.episode_ids = []

            def download_episode_ids(self, ids):
                ids = list(ids)
                self.episode_ids += ids
                return len(ids)

        pf = Prefetch()
        self.app.deezer_prefetch = pf
        self._login()
        self._subscribe()
        self.assertEqual(len(pf.episode_ids), 3)

    # -- the show's own "archive new episodes automatically" switch ----------

    def _prefetch(self):
        class Prefetch:
            def __init__(self):
                self.episode_ids = []

            def download_episode_ids(self, ids):
                ids = list(ids)
                self.episode_ids += ids
                return len(ids)

        pf = Prefetch()
        self.app.deezer_prefetch = pf
        return pf

    def _switch(self, cid, on):
        return self.client.post(
            "/api/podcast/" + cid + "/auto_archive", json={"on": on}
        )

    def test_a_new_subscription_takes_the_admins_default(self):
        from neezer.deezer import rules

        rules.save({"on_podcast": False})
        pf = self._prefetch()
        self._login()
        body = self._subscribe().get_json()
        self.assertFalse(body["auto_archive"])
        self.assertEqual(pf.episode_ids, [])

    def test_the_switch_off_keeps_a_show_out_of_the_archive(self):
        from neezer.deezer import backfill

        pf = self._prefetch()
        self._login()
        cid = self._subscribe().get_json()["id"]
        pf.episode_ids.clear()
        rv = self._switch(cid, False)
        self.assertEqual(rv.status_code, 200)
        self.assertFalse(rv.get_json()["auto_archive"])
        self.assertFalse(PodcastChannel[cid].auto_archive)
        # Neither the nightly sweep nor a refresh reaches it any more.
        alice = User.get(User.name == "alice")
        self.assertEqual(backfill.collect(alice.id, True, "all")[1], [])
        self.assertEqual(backfill.collect(alice.id, True, "podcasts")[1], [])
        self.assertEqual(backfill.archive_show(self.app, PodcastChannel[cid]), 0)
        self.assertEqual(pf.episode_ids, [])

    def test_turning_the_switch_on_queues_what_is_missing_once(self):
        from neezer.deezer import rules

        rules.save({"on_podcast": False})
        pf = self._prefetch()
        self._login()
        cid = self._subscribe().get_json()["id"]
        body = self._switch(cid, True).get_json()
        self.assertTrue(body["auto_archive"])
        # 3 listed, none on disk: 3 queued — on the background archiver, never
        # downloaded in the request.
        self.assertEqual(body["queued"], 3)
        self.assertEqual(len(pf.episode_ids), 3)
        self.assertEqual(body["archived_count"], 0)
        self.assertEqual(body["episode_count"], 3)
        self.assertNotIn("episodes", body)  # the answer stays small

    def test_the_refresh_queues_the_new_episodes_of_a_switched_on_show(self):
        from neezer.deezer.importer import DeezerImporter
        from neezer.deezer import backfill

        pf = self._prefetch()
        self._login()
        cid = self._subscribe().get_json()["id"]
        # A new episode comes out; the nightly refresh lists it.
        self.provider.shows["1002156761"][1].append(episode_obj(4, "Ep 4", ts=1782660790))
        DeezerImporter(self.provider, "alice").sync_podcasts(episode_limit=30)
        alice = User.get(User.name == "alice")
        missing = {str(e.id) for e in backfill.collect(alice.id, True, "all")[1]}
        self.assertIn(str(ids.episode_uuid("4")), missing)
        self.assertEqual(len(missing), 4)
        self.assertTrue(PodcastChannel[cid].auto_archive)

    def test_the_switch_is_the_admins_and_checks_what_it_is_given(self):
        self._login()
        cid = self._subscribe().get_json()["id"]
        self.assertEqual(self._switch(cid, "yes").status_code, 400)
        self.assertEqual(self.client.post("/api/podcast/" + cid + "/auto_archive").status_code, 400)
        self.assertEqual(self._switch("not-a-uuid", True).status_code, 404)
        self.assertEqual(self._switch(str(ids.show_uuid("1")), True).status_code, 404)
        UserManager.add("bob", "B0bb", admin=False)
        self.client.post("/api/logout")
        self.client.post("/api/login", json={"username": "bob", "password": "B0bb"})
        self.assertEqual(self._switch(cid, False).status_code, 403)
        self.assertTrue(PodcastChannel[cid].auto_archive)
        self.client.post("/api/logout")
        self.assertEqual(self._switch(cid, False).status_code, 401)

    def test_stream_archives_episode(self):
        self._login()
        self._subscribe()
        eid = str(ids.episode_uuid("1"))
        rv = self.client.get("/api/stream/" + eid)
        self.assertEqual(rv.status_code, 200)
        self.assertTrue(rv.data.startswith(b"ID3"))
        self.assertEqual(PodcastEpisode[ids.episode_uuid("1")].status, "completed")

    def test_stream_starts_before_the_episode_is_archived(self):
        # The whole point of the live path: a long episode must start playing
        # without waiting for the full download. Assert on the ORDER — the
        # response is handed back, and the archive is only published once the
        # body has been consumed.
        self._login()
        self._subscribe()
        eid = str(ids.episode_uuid("1"))
        episode = PodcastEpisode[ids.episode_uuid("1")]
        self.assertIsNone(episode.path)

        rv = self.client.get("/api/stream/" + eid)
        self.assertEqual(rv.status_code, 200)
        # Nothing has been read yet, so nothing can have been archived.
        self.assertIsNone(PodcastEpisode[ids.episode_uuid("1")].path)

        body = rv.get_data()
        self.assertTrue(body.startswith(b"ID3"))
        fresh = PodcastEpisode[ids.episode_uuid("1")]
        self.assertEqual(fresh.status, "completed")
        self.assertTrue(os.path.isfile(fresh.path))
        # And the bytes that were streamed are the bytes that got archived.
        with open(fresh.path, "rb") as fh:
            self.assertEqual(fh.read(), body)

    def test_second_play_is_served_from_the_archive(self):
        self._login()
        self._subscribe()
        eid = str(ids.episode_uuid("1"))
        self.client.get("/api/stream/" + eid).get_data()
        before = len(self.provider.streamed)

        rv = self.client.get("/api/stream/" + eid)
        self.assertEqual(rv.status_code, 200)
        self.assertTrue(rv.get_data().startswith(b"ID3"))
        # Served from disk — the podcast host is not hit again.
        self.assertEqual(len(self.provider.streamed), before)
        # And it is seekable now, unlike the first live play.
        self.assertEqual(rv.headers.get("Accept-Ranges"), "bytes")

    def test_export_show_as_zip(self):
        # Same bulk export a playlist gets, for a show: every episode archived
        # on demand and streamed into one ZIP.
        import io
        import zipfile

        self._login()
        self._subscribe()
        cid = str(ids.show_uuid("1002156761"))
        rv = self.client.get("/api/export/podcast/" + cid + "?fmt=flac")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.mimetype, "application/zip")

        zf = zipfile.ZipFile(io.BytesIO(rv.get_data()))
        names = zf.namelist()
        # One entry per episode, plus the playlist file the exporter writes.
        self.assertEqual(len([n for n in names if n.endswith(".mp3")]), 3)
        self.assertTrue(any(n.endswith(".m3u") for n in names))
        self.assertNotIn("_erreurs.txt", names)
        first = [n for n in names if n.endswith(".mp3")][0]
        self.assertTrue(zf.read(first).startswith(b"ID3"))

    def test_export_rejects_an_unknown_kind(self):
        self._login()
        self._subscribe()
        rv = self.client.get("/api/export/nope/" + str(ids.show_uuid("1002156761")))
        self.assertEqual(rv.status_code, 400)

    def test_export_unknown_show_is_404(self):
        self._login()
        self._subscribe()
        rv = self.client.get("/api/export/podcast/" + str(ids.show_uuid("999")) + "?fmt=flac")
        self.assertEqual(rv.status_code, 404)

    def test_unsubscribe(self):
        self._login()
        self._subscribe()
        cid = str(ids.show_uuid("1002156761"))
        rv = self.client.delete("/api/podcast/" + cid)
        self.assertEqual(rv.status_code, 204)
        self.assertEqual(PodcastChannel.select().count(), 0)

    def test_subscribe_requires_admin(self):
        UserManager.add("bob", "B0b")
        self.client.post("/api/login", json={"username": "bob", "password": "B0b"})
        rv = self._subscribe()
        self.assertEqual(rv.status_code, 403)

    def test_search_podcasts(self):
        self._login()
        self.provider.dz.api._search_results = [
            {
                "id": 42,
                "title": "Found Cast",
                "description": "d",
                "picture_xl": "http://img/xl.jpg",
                "nb_fan": 10,
            }
        ]
        r = self.client.get("/api/search/podcasts?q=found").get_json()
        self.assertEqual(len(r["podcasts"]), 1)
        self.assertEqual(r["podcasts"][0]["deezer_id"], "42")
        self.assertEqual(r["podcasts"][0]["cover"], "http://img/xl.jpg")

        # Also surfaced in the combined search (other sections just come back
        # empty since the mock only implements podcast search).
        r2 = self.client.get("/api/search?q=found").get_json()
        self.assertTrue(any(p["deezer_id"] == "42" for p in r2["podcasts"]))

    def test_search_podcasts_empty_query(self):
        self._login()
        r = self.client.get("/api/search/podcasts?q=").get_json()
        self.assertEqual(r["podcasts"], [])

    # -- an episode's audio is not one of the user's files -------------------

    def _write_wav(self, path, seconds=0.2):
        """Real, readable audio — the scanner WOULD import it if it were not a
        podcast episode (a fake MP3 would fail to tag and prove nothing)."""
        import struct
        import wave

        os.makedirs(os.path.dirname(path), exist_ok=True)
        frames = int(8000 * seconds)
        with wave.open(path, "wb") as fh:
            fh.setnchannels(1)
            fh.setsampwidth(2)
            fh.setframerate(8000)
            fh.writeframes(struct.pack("<h", 0) * frames)
        return path

    def _archived_episode(self):
        """Episode 1 archived exactly where the archiver puts it."""
        episode = PodcastEpisode[ids.episode_uuid("1")]
        path = library.episode_archive_path(
            self.archive, episode.channel.title, episode.publish_date, episode.title
        )
        self._write_wav(path)
        episode.path = path
        episode.status = "completed"
        episode.save()
        return episode

    def test_an_archived_episode_is_not_a_user_file(self):
        from neezer.db import Track
        from neezer.deezer import local

        self._login()
        cid = self._subscribe().get_json()["id"]
        episode = self._archived_episode()
        self.assertTrue(
            os.path.dirname(episode.path).startswith(
                os.path.join(self.archive, "Podcasts") + os.sep
            )
        )
        # A normal file dropped in the archive is a user's file, and stays one.
        self._write_wav(os.path.join(self.archive, "Ma chanson.wav"))

        out = local.scan_local(self.archive)
        self.assertEqual(out["added"], 1)
        self.assertFalse(Track.select().where(Track.path == episode.path).exists())

        titles = {
            t["title"] for t in self.client.get("/api/me/local").get_json()["tracks"]
        }
        self.assertEqual(titles, {"Ma chanson"})

        # The episode stays its own thing: listed, archived, and served from
        # disk by its own route.
        detail = self.client.get("/api/podcast/" + cid).get_json()
        ep = next(e for e in detail["episodes"] if e["id"] == str(episode.id))
        self.assertTrue(ep["archived"])
        rv = self.client.get("/api/stream/" + str(episode.id))
        self.assertEqual(rv.status_code, 200)
        self.assertTrue(rv.data.startswith(b"RIFF"))
        self.assertEqual(rv.headers.get("Accept-Ranges"), "bytes")
        rv.close()

        # Claimed by its row wherever it sits (a hand-moved archive): still
        # not a Track, and the scan adds nothing.
        moved = os.path.join(self.archive, "hors-podcast.wav")
        os.replace(episode.path, moved)
        episode.path = moved
        episode.save()
        out = local.scan_local(self.archive)
        self.assertEqual(out["added"], 0)
        self.assertFalse(Track.select().where(Track.path == moved).exists())

    def test_a_duplicate_track_left_by_an_old_scan_is_not_listed(self):
        """The upgrade path: an older server's scan made a Track from an
        episode's audio (no Deezer id, so it looked like an upload). It must
        disappear from "Mes fichiers" without the audio being deleted."""
        from neezer.db import Album, Artist, Folder, Track

        self._login()
        cid = self._subscribe().get_json()["id"]
        episode = self._archived_episode()
        with self.app.app_context():
            root = library.get_root_folder(self.archive)
            folder = Folder.create(
                root=False, name="Podcasts", path=os.path.dirname(episode.path),
                parent=root,
            )
            artist = Artist.create(name="Test Podcast")
            album = Album.create(name="Test Podcast", artist=artist)
            duplicate = Track.create(
                id=ids.local_track_uuid(episode.path), deezer_id=None,
                disc=1, number=1, title=episode.title, duration=episode.duration,
                album=album, artist=artist, bitrate=128, path=episode.path,
                last_modification=int(os.path.getmtime(episode.path)),
                root_folder=root, folder=folder,
            )

        titles = {
            t["title"] for t in self.client.get("/api/me/local").get_json()["tracks"]
        }
        self.assertNotIn(episode.title, titles)

        # Nothing is deleted: neither the row nor the audio. Only the listing
        # leaves it out.
        self.assertTrue(Track.select().where(Track.id == duplicate.id).exists())
        self.assertTrue(os.path.isfile(episode.path))
        detail = self.client.get("/api/podcast/" + cid).get_json()
        self.assertTrue(
            next(e for e in detail["episodes"] if e["id"] == str(episode.id))["archived"]
        )
        # And a later scan does not create a second one nor prune it.
        from neezer.deezer import local

        self.assertEqual(local.scan_local(self.archive), {"added": 0, "removed": 0})
        self.assertEqual(
            Track.select().where(Track.path == episode.path).count(), 1
        )
