# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A body that is not a JSON object, or a number no column can hold, is the
route's own refusal — never the catch-all's 500 and a traceback per request.

``request.get_json(silent=True) or {}`` kept a list or a string (truthy), and
the ``.get`` that followed raised. ``1e999`` parses as ``inf`` and ``int(inf)``
is an ``OverflowError`` nobody caught.
"""

from neezer.db import Meta, Playlist, PodcastChannel, PodcastEpisode, User

from . import no_network
from .test_detach_a import _AppCase

NOT_AN_OBJECT = ([1], "x", 7)


class NonObjectBodyTestCase(_AppCase):
    ROUTES = (
        ("put", "/api/discover/prefs"),
        ("post", "/api/discover/mute"),
        ("put", "/api/releases/settings"),
        ("put", "/api/me/accounts/default"),
        ("put", "/api/me/accounts/nope"),
        ("post", "/api/me/accounts/nope/import"),
        ("put", "/api/me/accounts/nope/library/tracks"),
        ("post", "/api/import/playlist/nope/save"),
        ("post", "/api/genre/tags"),
        ("patch", "/api/genre/tags/999999"),
        ("post", "/api/genre/tree/edge"),
        ("post", "/api/genre/tree/move"),
        ("post", "/api/genre/label"),
        ("post", "/api/genre/bulk/preview"),
        ("post", "/api/genre/bulk"),
        ("post", "/api/genre/references/import"),
        ("post", "/api/genre/embeddings"),
        ("put", "/api/genre/model"),
        ("post", "/api/genre/embed"),
        ("post", "/api/genre/share/import"),
    )

    def test_a_list_or_a_string_is_never_a_500(self):
        for method, url in self.ROUTES:
            for body in NOT_AN_OBJECT:
                with self.subTest(method=method, url=url, body=body):
                    rv = getattr(self.client, method)(url, json=body)
                    self.assertLess(rv.status_code, 500, rv.get_data(as_text=True))


class NonFiniteNumberTestCase(_AppCase):
    def test_an_infinite_count_in_a_flow_refill_is_not_a_500(self):
        track = self.make_track()
        rv = self.client.post(
            "/api/flow/next",
            data='{"n": 1e999, "heard": [{"id": "%s", "s": 1e999}]}' % track.id,
            content_type="application/json",
        )
        self.assertLess(rv.status_code, 500, rv.get_data(as_text=True))

    def test_a_history_cursor_no_column_can_hold_is_a_400(self):
        for raw in ("1" + "0" * 30, "-1" + "0" * 30):
            rv = self.client.get(
                "/api/history?before=2026-01-01T00:00:00&before_id=" + raw
            )
            self.assertEqual(rv.status_code, 400, rv.get_data(as_text=True))

    def test_a_history_date_at_the_ends_of_the_calendar_is_a_400(self):
        for raw in ("0001-01-01T00:00:00%2B14:00", "9999-12-31T23:59:59-14:00"):
            with self.subTest(raw):
                rv = self.client.get(f"/api/history?before={raw}&before_id=1")
                self.assertEqual(rv.status_code, 400, rv.get_data(as_text=True))


#: What a client can put where a number goes: written in JSON as is.
ODD_NUMBERS = ("1e999", "-1e999", "NaN", "1" + "0" * 400, "true", '"x"', '"nan"', "[1]", "{}")


class EveryNumberTestCase(_AppCase):
    """Each number a route reads, sent each odd value: the route's own answer
    (a 400, or its default), never a 500."""

    BODIES = (
        ("post", "/api/radio/next", '{"seed": {"kind": "artist", "id": "x"}, "n": %s}'),
        ("post", "/api/flow/next", '{"n": %s}'),
        ("post", "/api/flow/next", '{"heard": [{"id": "TRACK", "s": %s}]}'),
        ("put", "/api/discover/prefs", '{"level": %s}'),
        ("post", "/api/listen", '{"deezer_id": "TRACK", "listened": %s}'),
        ("post", "/api/settings", '{"upload_quota_gb": %s}'),
        ("post", "/api/analysis/backfill", '{"workers": %s}'),
        ("put", "/api/analysis/schedule", '{"enabled": false, "hours": %s}'),
        ("post", "/api/genre/embeddings", '{"workers": %s}'),
        ("post", "/api/genre/label", '{"track": "TRACK", "tag": %s}'),
        ("post", "/api/genre/tree/edge", '{"child": %s, "parent": %s}'),
        ("post", "/api/genre/tree/move", '{"child": "House", "parent": "Techno", "weight": %s}'),
        ("post", "/api/genre/tree/edge", '{"child": "House", "parent": "Techno", "weight": %s}'),
        ("post", "/api/genre/bulk/preview", '{"tag": %s, "tracks": ["TRACK"]}'),
        ("put", "/api/genre/model", '{"labels": ["a", "b"], "weights": "AAAA", "dim": %s}'),
        ("put", "/api/genre/model",
         '{"labels": ["a", "b"], "weights": "AAAA", "dim": 2, "kind": "mlp", "hidden": %s}'),
        ("post", "/api/genre/share/import",
         '{"format": "neezer-genre", "version": 1, "tags": [], "head": {"dim": %s}}'),
        ("post", "/api/track/TRACK/share", '{"ttl": %s}'),
        ("post", "/api/playlist/PLAYLIST/share", '{"ttl": %s}'),
        ("post", "/api/admin/invites", '{"expires_in": %s}'),
        ("post", "/api/party/PARTY/state", '{"track": {"id": "TRACK"}, "t": %s, "p": %s}'),
        ("post", "/api/explorer/discover", '{"style": "house", "level": %s}'),
        ("post", "/api/podcast/progress", '{"episode_id": "EPISODE", "position": %s}'),
    )
    QUERIES = (
        "/api/search?q=a&limit=%s",
        "/api/podcast/search?q=a&limit=%s",
        "/api/history?limit=%s",
        "/api/history/summary?days=%s",
        "/api/admin/users?limit=%s",
        "/api/admin/invites?limit=%s",
        "/api/analysis/todo?limit=%s",
        "/api/genre/candidates?limit=%s",
        "/api/genre/pool?limit=%s",
        "/api/moods/calme?limit=%s",
        "/api/youtube/search?q=a&limit=%s",
        "/api/audio/edges/TRACK?threshold=%s",
        "/api/playlist/PLAYLIST/recommendations?limit=%s",
        "/api/onboarding/artists?limit=%s",
        "/api/onboarding/search?q=a&limit=%s",
    )

    def setUp(self):
        super().setUp()
        self.track = self.make_track()
        self.playlist = Playlist.create(user=User.get(User.name == "alice"), name="P")

        channel = PodcastChannel.create(url="x", title="S", user=self.playlist.user)
        episode = PodcastEpisode.create(channel=channel, title="E", stream_url="x")
        self.names = {
            "TRACK": self.track.id, "PLAYLIST": self.playlist.id, "EPISODE": episode.id,
            "PARTY": self.client.post("/api/party", json={}).get_json().get("id"),
        }

    def _ids(self, text):
        for name, value in self.names.items():
            text = text.replace(name, str(value))
        return text

    def test_in_a_body(self):
        reached = set()
        for method, url, body in self.BODIES:
            for odd in ODD_NUMBERS:
                with self.subTest(url=url, body=body[:70], odd=odd[:12]):
                    rv = getattr(self.client, method)(
                        self._ids(url), data=self._ids(body).replace("%s", odd),
                        content_type="application/json",
                    )
                    self.assertNotEqual(rv.status_code, 500, rv.get_data(as_text=True))
                    said = (rv.get_json(silent=True) or {}).get("error")
                    if rv.status_code != 405 and said != "not found":
                        reached.add((url, body))
        self.assertEqual([b[1:] for b in self.BODIES if (b[1], b[2]) not in reached], [])

    def test_in_a_query(self):
        for url in self.QUERIES:
            for odd in ("1e999", "nan", "1" + "0" * 400, "-1" + "0" * 30, "x", ""):
                with self.subTest(url=url, odd=odd[:12]):
                    rv = self.client.get(self._ids(url) % odd)
                    self.assertNotEqual(rv.status_code, 500, rv.get_data(as_text=True))

    def test_a_tag_id_no_column_holds(self):
        rv = self.client.patch("/api/genre/tags/1" + "0" * 30, json={"name": "x"})
        self.assertEqual(rv.status_code, 404)

    def test_the_quota_kept_is_one_that_can_be_read_back(self):
        from neezer.webui import _quota_gb, _set_quota_gb

        ctx = self.app.app_context()
        ctx.push()
        self.addCleanup(ctx.pop)
        _set_quota_gb(5)
        self.assertEqual(_quota_gb(), 5.0)
        for stored in ("inf", "nan", "1e300"):
            Meta.update(value=stored).where(Meta.key == "upload_quota_gb").execute()
            self.assertLessEqual(_quota_gb(), 1_000_000.0, stored)


class SubsonicNumberTestCase(_AppCase):
    QUERIES = (
        "getRandomSongs?size=%s", "getRandomSongs?fromYear=%s", "getRandomSongs?toYear=%s",
        "getAlbumList?type=byYear&fromYear=%s&toYear=2000",
        "getAlbumList2?type=byYear&fromYear=1990&toYear=%s",
        "getAlbumList2?type=newest&offset=%s", "search?any=abc&newerThan=%s",
        "search3?query=abc&songCount=%s", "getChatMessages?since=%s",
        "getIndexes?ifModifiedSince=%s", "getIndexes?musicFolderId=%s",
        "getMusicDirectory?id=%s", "setRating?id=TRACK&rating=%s", "star?id=%s",
        "scrobble?id=TRACK&time=%s", "updatePlaylist?playlistId=PLAYLIST&songIndexToRemove=%s",
        "getNewestPodcasts?count=%s", "stream?id=TRACK&maxBitRate=%s",
        "getCoverArt?id=TRACK&size=%s",
    )

    def test_a_subsonic_number_is_answered_in_subsonic(self):
        no_network(self)
        track = self.make_track()
        playlist = Playlist.create(user=User.get(User.name == "alice"), name="P")
        for url in self.QUERIES:
            url = url.replace("TRACK", str(track.id)).replace("PLAYLIST", str(playlist.id))
            for odd in ("1e999", "nan", "9" * 19, "1" + "0" * 30, "-1" + "0" * 30, "1" + "0" * 400):
                with self.subTest(url=url, odd=odd[:22]):
                    with self.assertNoLogs("neezer.api", "ERROR"):
                        rv = self.client.get(
                            f"/rest/{url % odd}&u=alice&p=Alic3&c=tests&f=json"
                        )
                    self.assertNotEqual(rv.status_code, 500, rv.get_data(as_text=True)[:200])
                    rv.close()
