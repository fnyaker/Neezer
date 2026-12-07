# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Exports to another service (``neezer/webui/services.py``), one test per
finding of the audit.

* The list file reads the disk for a bounded number of tracks (it read one or
  two files per track for up to 10 000 rows, inside the request).
* A refused Spotify configuration leaves the saved one in place.
* A token refreshed by an export never brings back a link its owner removed,
  and an unexpected failure is reported in words, not as the exception's text.
* A body that is not a JSON object is a refusal, never a 500 (also the admin
  routes of ``storage.py`` and ``youtube.py``).
"""

import csv
import io
import json
import unittest
from unittest import mock

from neezer.db import Meta, ServiceLink, User
from neezer.services import match
from neezer.webui import services as S

from . import test_services

# Borrowed as plain functions: importing the class would run its suite again.
_Services = test_services.ServicesTestCase.__dict__
CLIENT_ID = test_services.CLIENT_ID


class _Case(unittest.TestCase):
    setUp = _Services["setUp"]
    tearDown = _Services["tearDown"]
    _login = _Services["_login"]
    _fill = _Services["_fill"]
    _link_spotify = _Services["_link_spotify"]
    _configure = _Services["_configure"]
    _run = _Services["_run"]


class ListFileTestCase(_Case):
    def test_the_disk_is_read_for_a_bounded_number_of_tracks(self):
        reads = []
        real = match._isrc_of

        def spy(track):
            reads.append(str(track.id))
            return real(track)

        with mock.patch.object(match, "_isrc_of", spy), mock.patch.object(
            S, "LIST_DISK_TRACKS", 2, create=True
        ):
            r = self.alice.get(f"/api/services/list/playlist/{self.pl.id}?fmt=csv")
        self.assertEqual(r.status_code, 200)
        self.assertEqual(len(reads), 2)  # was 4: one per track, whatever the list's size
        rows = list(csv.reader(io.StringIO(r.get_data(as_text=True).lstrip("﻿"))))
        # Every title is still in the file, and the first still carries its ISRC.
        self.assertEqual(len(rows), 1 + len(self.tracks))
        self.assertIn("BEEF10900001", rows[1])
        self.assertIn("Introuvable", rows[4])

    def test_a_usual_list_is_read_in_full(self):
        reads = []
        real = match._isrc_of

        def spy(track):
            reads.append(1)
            return real(track)

        with mock.patch.object(match, "_isrc_of", spy):
            r = self.alice.get(f"/api/services/list/playlist/{self.pl.id}?fmt=csv")
        self.assertEqual(r.status_code, 200)
        self.assertEqual(len(reads), len(self.tracks))
        self.assertGreaterEqual(S.LIST_DISK_TRACKS, 500)


class SpotifyAppTestCase(_Case):
    def _saved(self):
        with self.app.app_context():
            return {
                row.key: row.value
                for row in Meta.select().where(
                    Meta.key.in_([S.SPOTIFY_CLIENT_KEY, S.SPOTIFY_REDIRECT_KEY])
                )
            }

    def test_a_refused_configuration_keeps_the_saved_one(self):
        self._configure()
        before = self._saved()
        self.assertEqual(before[S.SPOTIFY_CLIENT_KEY], CLIENT_ID)
        with mock.patch.object(S, "_redirect_here", lambda: "https://x.example/" + "a" * 300):
            r = self.alice.put("/api/services/spotify/app", json={"client_id": "f" * 32})
        self.assertEqual(r.status_code, 400)
        self.assertEqual(self._saved(), before)  # was {}: Spotify unconfigured for everybody

    def test_saving_and_clearing_still_work(self):
        self._configure()
        r = self.alice.put("/api/services/spotify/app", json={"client_id": "f" * 32})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(self._saved()[S.SPOTIFY_CLIENT_KEY], "f" * 32)
        r = self.alice.put("/api/services/spotify/app", json={"client_id": ""})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(self._saved(), {})


class ExportJobTestCase(_Case):
    def test_a_refreshed_token_never_brings_back_a_removed_link(self):
        self._configure()
        self._link_spotify()
        with self.app.app_context():
            uid = User.get(name="alice").id
            client = S._client("spotify", uid)
            # The person unlinks while the export runs…
            self.assertEqual(self.alice.delete("/api/services/spotify").status_code, 200)
            self.assertEqual(ServiceLink.select().count(), 0)
            # …then the export refreshes its token.
            client.on_update({"access_token": "new", "refresh_token": "RT9", "expires_at": 1})
            self.assertEqual(ServiceLink.select().count(), 0)  # was 1: linked again

    def test_a_refreshed_token_is_still_kept_for_a_live_link(self):
        from neezer.managers.user import decrypt_password

        self._configure()
        self._link_spotify()
        with self.app.app_context():
            client = S._client("spotify", User.get(name="alice").id)
            client.on_update({"access_token": "new", "refresh_token": "RT9", "expires_at": 1})
            row = ServiceLink.get()
            self.assertEqual(json.loads(decrypt_password(row.data))["refresh_token"], "RT9")
            self.assertEqual(row.account, "Léa")

    def test_an_unexpected_failure_is_told_in_words_not_as_the_exception(self):
        class Broken:
            name = "Spotify"

            def find(self, want):
                raise RuntimeError("/srv/secret/path token=abc123")

        with mock.patch.object(S, "_client", lambda service, uid: Broken()):
            job = self._run(self.alice, "spotify")
        self.assertFalse(job["running"])
        self.assertTrue(job["error"])
        self.assertNotIn("secret", job["error"])
        self.assertNotIn("abc123", job["error"])


class NonObjectBodyTestCase(_Case):
    ROUTES = (
        ("put", "/api/services/spotify/app"),
        ("post", "/api/services/youtube/connect"),
        ("post", "/api/services/spotify/export"),
        ("post", "/api/archive/backfill"),
        ("put", "/api/youtube/settings"),
    )

    def test_a_list_or_a_string_is_never_a_500(self):
        for method, url in self.ROUTES:
            for body in ([1], "x", 7):
                with self.subTest(url=url, body=body):
                    r = getattr(self.alice, method)(url, json=body)
                    # 503 is a route's own answer (Deezer switched off); 500 is the catch-all.
                    self.assertNotEqual(r.status_code, 500, r.get_data(as_text=True)[:200])
                    self.assertNotEqual(r.status_code, 404, url)


if __name__ == "__main__":
    unittest.main()
