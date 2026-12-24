# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The smaller modules of the web blueprint, one class per audit finding.

* ``AccentedAccountTestCase`` — an account named « Chloé » is deleted from the
  dashboard (``hmac.compare_digest`` refuses non-ASCII ``str``: it was a 500).
* ``AnalysisPlanTestCase`` — ``plan()['todo']`` counts a track once.
* ``ApkCacheTestCase`` — a fetched native split keeps the other files of the
  same version; a ``ready`` job whose file is gone starts a fetch; delays are
  whole seconds.
* ``PrivateStandInTestCase`` — a private upload is never spread to everybody's
  lists, by the auto-match or by an admin's replacement.
* ``CreditLinksTestCase`` — « Édith Piaf » links to her artist page on SQLite.
* ``JobTableTestCase`` — a running job is never evicted, single jobs are
  bounded per account.
* ``StatementCountTestCase`` — the three N+1 the audit measured.
"""

import os
import threading
import time
from unittest import mock

from neezer.db import (
    Playlist,
    PlaylistTrack,
    StarredTrack,
    Track,
    TrackAnalysis,
    User,
    now,
)
from neezer.deezer import library
from neezer.managers.user import UserManager
from neezer.webui import androidapk

from . import test_gain_repair as _gr
from . import test_webui as _tw
from .test_deezer import count_statements
from .test_detach_a import _AppCase


class _TwoAccounts(_AppCase):
    def setUp(self):
        super().setUp()
        UserManager.add("bob", "B0bb")
        self.alice = User.get(User.name == "alice")
        self.bob = User.get(User.name == "bob")
        self.bob_client = self.app.test_client()
        rv = self.bob_client.post("/api/login", json={"username": "bob", "password": "B0bb"})
        self.assertEqual(rv.status_code, 200)


class AccentedAccountTestCase(_TwoAccounts):
    def test_an_account_with_an_accent_is_deleted_by_typing_its_name(self):
        UserManager.add("Chloé", "Chl03chloe")
        target = User.get(User.name == "Chloé")
        url = f"/api/admin/users/{target.id}"
        rv = self.client.delete(url, json={"confirm": "Chloe"})
        self.assertEqual(rv.status_code, 400)
        self.assertEqual(rv.get_json()["code"], "confirm_mismatch")
        rv = self.client.delete(url, json={"confirm": "Zoë"})
        self.assertEqual(rv.status_code, 400)
        self.assertTrue(User.select().where(User.id == target.id).exists())
        # A phone keyboard may send the accent decomposed (e + U+0301).
        rv = self.client.delete(url, json={"confirm": " Chloé "})
        self.assertEqual(rv.status_code, 200, rv.get_json())
        self.assertFalse(User.select().where(User.id == target.id).exists())

    def test_an_accented_guess_at_a_plain_name_is_a_mismatch_not_a_500(self):
        rv = self.client.delete(f"/api/admin/users/{self.bob.id}", json={"confirm": "bôb"})
        self.assertEqual(rv.status_code, 400)
        self.assertEqual(rv.get_json()["code"], "confirm_mismatch")


class AnalysisPlanTestCase(_tw.unittest.TestCase):
    setUp = _tw.WebUITestCase.setUp
    tearDown = _tw.WebUITestCase.tearDown
    _archived = _gr.LoudnessRepairTest._archived
    _lost_row = _gr.LoudnessRepairTest._lost_row

    def test_a_track_with_two_things_to_do_is_counted_once(self):
        from neezer.webui import analysis as wa

        track_id = self._archived(audio=False)
        # Lost loudness AND no verdict from the current head: one track.
        self._lost_row(track_id)
        with self.app.app_context():
            self.assertIsNone(TrackAnalysis.get(TrackAnalysis.track == track_id).decided_head)
            p = wa.plan()
        self.assertEqual(p["total"], 1)
        self.assertEqual(p["lost_loudness"], 1)
        self.assertEqual(p["todo"], 1)
        self.assertEqual(p["current"], 0)


class _Resp:
    def __init__(self, url, data, code=200):
        self.url, self._data, self.status_code = url, data, code
        self.headers = {"Content-Length": str(len(data))}

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False

    def raise_for_status(self):
        pass

    def iter_content(self, n):
        yield self._data


class ApkCacheTestCase(_AppCase):
    def setUp(self):
        super().setUp()
        androidapk._apk_jobs.clear()
        self.cfg = self.app.config["WEBAPP"]
        self.cfg["android_native_version"] = "v1.6.3"
        self.cfg["android_native_apk"] = None
        self.folder = os.path.join(self.cfg["cache_dir"], "android")
        os.makedirs(self.folder, exist_ok=True)
        self.body = _tw.apk_zip()

    def tearDown(self):
        androidapk._apk_jobs.clear()
        super().tearDown()

    def _put(self, name):
        with open(os.path.join(self.folder, name), "wb") as fh:
            fh.write(self.body)

    def test_a_split_keeps_the_other_files_of_its_version(self):
        for name in (
            "neezer-native-v1.6.3-x86_64.apk",
            "neezer-native-v1.6.3.apk",
            "neezer-native-v1.6.2-arm64-v8a.apk",
            "neezer-native-v1.6.2.apk",
            "neezer-1.6.2.apk",
        ):
            self._put(name)
        dest = os.path.join(self.folder, "neezer-native-v1.6.3-arm64-v8a.apk")
        with mock.patch.object(
            androidapk.requests, "get",
            return_value=_Resp("https://objects.githubusercontent.com/x", self.body),
        ):
            androidapk._download("https://github.com/x", dest, androidapk.NATIVE)
        self.assertEqual(
            sorted(os.listdir(self.folder)),
            [
                "neezer-1.6.2.apk",  # the WebView channel's own
                "neezer-native-v1.6.3-arm64-v8a.apk",
                "neezer-native-v1.6.3-x86_64.apk",
                "neezer-native-v1.6.3.apk",
            ],
        )

    def test_a_ready_job_whose_file_is_gone_fetches_at_once(self):
        dest = androidapk._native_cache_path(self.cfg, "v1.6.3", "arm64-v8a")
        androidapk._apk_jobs[dest] = {
            "state": "ready", "error": None, "at": time.monotonic(), "thread": None,
        }
        started = threading.Event()
        with mock.patch.object(androidapk, "_fetch", lambda *a, **k: started.set()):
            self.assertIsNone(androidapk.ensure_native_apk(self.cfg, "arm64-v8a"))
            self.assertTrue(started.wait(5), "no worker was started: the 202 was backed by nothing")
            androidapk._apk_jobs[dest]["thread"].join(5)
            # A FAILED fetch is still remembered for APK_RETRY.
            started.clear()
            androidapk._apk_jobs[dest] = {
                "state": "failed", "error": "OSError", "at": time.monotonic(), "thread": None,
            }
            self.assertIsNone(androidapk.ensure_native_apk(self.cfg, "arm64-v8a"))
            self.assertFalse(started.wait(0.2))

    def test_retry_after_is_whole_seconds(self):
        apk = os.path.join(self.cfg["cache_dir"], "not-an-apk.apk")
        with open(apk, "wb") as fh:
            fh.write(b"nope")
        self.cfg["android_native_apk"] = apk
        rv = self.client.get("/api/android/native-apk?abi=arm64-v8a")
        self.assertEqual(rv.status_code, 502)
        self.assertEqual(rv.headers["Retry-After"], "30")


class PrivateStandInTestCase(_TwoAccounts):
    """A private upload is never spread to everybody's lists."""

    def setUp(self):
        super().setUp()
        from neezer.webui import availability

        availability._single_running.clear()
        self.dead = self.make_track("1", "Blue Monday")
        Track.update(unavailable=now()).where(Track.id == self.dead.id).execute()
        self.dead = Track[self.dead.id]
        # Bob's own rip of it, private.
        upload = self.make_track("2", "Blue Monday")
        path = os.path.join(self.archive, "bob-rip.flac")
        with open(path, "wb") as fh:
            fh.write(b"audio")
        Track.update(
            deezer_id=None, owner=self.bob, path=path, last_modification=int(time.time())
        ).where(Track.id == upload.id).execute()
        self.upload = Track[upload.id]
        # Alice has the dead title in a playlist and in her favourites.
        self.pl = Playlist.create(user=self.alice, name="Mine")
        self.pl.add(self.dead)
        StarredTrack.create(user=self.alice, starred=self.dead, date=now())

    def _untouched(self):
        self.assertEqual([t.id for t in self.pl.get_tracks()], [self.dead.id])
        self.assertTrue(
            StarredTrack.select().where(StarredTrack.starred == self.dead.id).exists()
        )
        self.assertFalse(
            StarredTrack.select().where(StarredTrack.starred == self.upload.id).exists()
        )
        self.assertTrue(Track.select().where(Track.id == self.dead.id).exists())

    def test_a_private_upload_is_not_a_candidate(self):
        from neezer.deezer import automatch as am

        self.assertEqual(am.local_candidates(self.dead), [])
        # The same file in the shared library is one.
        Track.update(owner=None).where(Track.id == self.upload.id).execute()
        self.assertEqual([c.id for c in am.local_candidates(self.dead)], [str(self.upload.id)])

    def test_the_auto_match_never_applies_a_private_stand_in(self):
        from types import SimpleNamespace

        from neezer.deezer import automatch as am
        from neezer.webui import automatch as wam

        best = am.Candidate("local", str(self.upload.id), "Blue Monday", "Artist", 200)
        verdict = SimpleNamespace(status="match", reason="", score=0.999, tried=[], best=best)
        with mock.patch.object(am, "decide", return_value=verdict):
            out = wam.process(self.app, self.dead.id)
        self.assertEqual(out["status"], "skipped", out)
        self._untouched()

    def test_an_admin_cannot_spread_somebodys_upload_either(self):
        rv = self.client.post(
            "/api/replace", json={"from": str(self.dead.id), "to": str(self.upload.id)}
        )
        self.assertEqual(rv.status_code, 404, rv.get_json())
        self._untouched()


class CreditLinksTestCase(_AppCase):
    def test_an_accented_capital_still_links_to_the_artist(self):
        from neezer.webui import credits

        edith = library.upsert_artist("4242", "Édith Piaf")
        library.upsert_artist("4243", "Benjamin Biolay")
        with self.app.test_request_context():
            links = credits._links({"composer": ["Édith Piaf", "Benjamin Biolay", "Nobody"]})
        self.assertEqual(links["édith piaf"]["deezer_id"], "4242")
        self.assertEqual(links["édith piaf"]["id"], str(edith.id))
        self.assertEqual(links["benjamin biolay"]["deezer_id"], "4243")
        self.assertNotIn("nobody", links)


class JobTableTestCase(_TwoAccounts):
    def setUp(self):
        super().setUp()
        from neezer.webui import availability

        self.av = availability
        with availability._jobs_lock:
            availability._jobs.clear()
            availability._single_running.clear()

    def tearDown(self):
        with self.av._jobs_lock:
            self.av._jobs.clear()
            self.av._single_running.clear()
        super().tearDown()

    def test_a_running_job_is_never_evicted(self):
        av = self.av
        oldest = av._new_job("delete-many", self.alice.id)  # still running
        finished = [av._new_job("replace", self.alice.id) for _ in range(av._JOBS_MAX - 1)]
        for job_id in finished:
            av._finish_job(job_id, ok=True)
        av._new_job("replace", self.alice.id)
        self.assertIn(oldest, av._jobs, "the running job lost its own progress")
        self.assertEqual(sum(1 for j in finished if j in av._jobs), av._JOBS_MAX - 1 - 10)
        rv = self.client.get(f"/api/replace/status/{oldest}")
        self.assertEqual(rv.status_code, 200)
        self.assertTrue(rv.get_json()["running"])

    def test_a_job_does_not_exist_for_another_account(self):
        a, b = self.make_track("1", "A"), self.make_track("2", "B")
        body = {"from": str(a.id), "to": str(b.id)}
        job = self.client.post("/api/replace", json=body).get_json()["job"]
        url = f"/api/replace/status/{job}"
        mine = self.client.get(url)
        self.assertEqual(mine.status_code, 200)
        self.assertNotIn("user", mine.get_json())
        theirs = self.bob_client.get(url)
        unknown = self.bob_client.get("/api/replace/status/nope")
        self.assertEqual((theirs.status_code, theirs.data), (404, unknown.data))

    def test_single_jobs_are_bounded_per_account(self):
        av = self.av
        a, b = self.make_track("1", "A"), self.make_track("2", "B")
        gate, started = threading.Event(), []

        def slow(app, job_id, *args):
            started.append(job_id)
            gate.wait(10)
            av._finish_job(job_id, ok=True)

        body = {"from": str(a.id), "to": str(b.id)}
        with mock.patch.object(av, "_run_replace", slow):
            codes = [self.bob_client.post("/api/replace", json=body) for _ in range(6)]
            self.assertEqual(
                [rv.status_code for rv in codes], [200] * av.SINGLE_JOBS_PER_USER + [429, 429]
            )
            self.assertEqual(codes[-1].headers["Retry-After"], "2")
            # Somebody else is not held back by Bob's jobs.
            self.assertEqual(self.client.post("/api/replace", json=body).status_code, 200)
            gate.set()
            for _ in range(6000):
                with av._jobs_lock:
                    if not av._single_running:
                        break
                time.sleep(0.01)
            self.assertEqual(av._single_running, {})
            self.assertEqual(self.bob_client.post("/api/replace", json=body).status_code, 200)
        for _ in range(6000):
            with av._jobs_lock:
                if not av._single_running:
                    break
            time.sleep(0.01)


class StatementCountTestCase(_TwoAccounts):
    def test_the_unavailable_list_reads_its_playlists_in_one_statement(self):
        def dead(n):
            rows = [self.make_track(str(100 + i), f"Gone {i}") for i in range(n)]
            Track.update(unavailable=now()).where(Track.id << [r.id for r in rows]).execute()
            return rows

        def count():
            with count_statements() as statements:
                body = self.bob_client.get("/api/unavailable").get_json()
            return sum(statements.values()), body

        rows = dead(3)
        mine = Playlist.create(user=self.bob, name="B mine")
        public = Playlist.create(user=self.alice, name="A public", public=True)
        private = Playlist.create(user=self.alice, name="Secret")
        for pl in (mine, public, private):
            for r in rows:
                pl.add(r)
        mine.add(rows[0])  # twice in the same playlist: named once
        few, body = count()
        for entry in body["tracks"]:
            self.assertEqual(
                entry["playlists"],
                [{"id": str(public.id), "title": "A public"}, {"id": str(mine.id), "title": "B mine"}],
            )
        self.assertEqual(len(body["tracks"]), 3)
        # Twenty more dead titles in the playlist: the same statement count.
        for i in range(20):
            row = self.make_track(str(500 + i), f"Gone more {i}")
            Track.update(unavailable=now()).where(Track.id == row.id).execute()
            mine.add(row)
        many, body = count()
        self.assertEqual(len(body["tracks"]), 23)
        self.assertEqual(many, few, "one statement per dead title is back")

    def test_a_deletion_finds_its_positions_without_building_the_playlist(self):
        from neezer.webui import availability

        a, b, c = (self.make_track(str(i), f"T{i}") for i in (1, 2, 3))
        pl = Playlist.create(user=self.bob, name="P")
        for t in (a, b, a, c, a):
            pl.add(t)
        with mock.patch.object(
            Playlist, "get_tracks", side_effect=AssertionError("built every Track of the playlist")
        ):
            playlists, _favorites = availability._remove_everywhere(self.app, a, self.bob.id, False)
        self.assertEqual(playlists, 1)
        rows = list(
            PlaylistTrack.select(PlaylistTrack.track, PlaylistTrack.index)
            .where(PlaylistTrack.playlist == pl.id)
            .order_by(PlaylistTrack.index)
            .tuples()
        )
        self.assertEqual([(str(t), i) for t, i in rows], [(str(b.id), 0), (str(c.id), 1)])

    def test_the_analysis_queue_reads_its_batch_once(self):
        from flask import request

        from neezer.webui import analysis as wa

        refs = [str(self.make_track(str(700 + i), f"Q{i}").deezer_id) for i in range(30)]
        with self.app.test_request_context():
            request.webuser = self.bob
            with count_statements() as statements:
                accepted = wa._queue_missing(refs)
        self.assertEqual(accepted, [])  # nothing is archived: nothing to measure
        self.assertEqual(sum(statements.values()), 1, statements)


class NumericVersionTestCase(_AppCase):
    def test_a_version_the_config_read_as_a_number_is_text(self):
        cfg = self.app.config["WEBAPP"]
        cfg["android_version"] = 2
        cfg["android_native_version"] = 1.6
        self.assertEqual(androidapk.declared_version(cfg), "2")
        self.assertEqual(androidapk.native_version(cfg), "1.6")
        rv = self.client.get("/api/version")
        self.assertEqual(rv.status_code, 200, rv.get_data()[:200])
        self.assertEqual(rv.get_json()["android"]["version"], "2")
