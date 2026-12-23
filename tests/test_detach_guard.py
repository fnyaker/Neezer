# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic API server.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The guard of the Deezer detachment (D18): what the app is allowed to ask Deezer.

A spy stands in for the Deezer client, answers every call with nothing and
remembers its name. Every route of ``/api`` is then visited, with every method
it takes and a sample id in each path slot, as the account owner. The calls the
spy heard must all be on ``ALLOWED``: fetching sound, searching the catalogue,
reading the pages of what is being looked at, probing a track, the audio
reference of the automatch. Anything else is the app reading the user's account
or writing to it again, and fails here by name.
"""

import re
import threading
import unittest
from unittest import mock

from neezer.db import Track
from neezer.deezer.provider import DeezerProvider

from . import no_network
from .test_detach_a import _AppCase

#: ``gateway|api.method`` — each is a way of getting SOUNDS or catalogue FACTS.
ALLOWED = {
    # sound: the stream URL and the track's own record
    "gw.get_track",
    "gw.get_tracks",
    "gw.get_tracks_data",
    "gw.get_track_url",
    "gw.get_user_data",
    "gw.get_track_token",
    "gw.get_track_lyrics",
    # catalogue pages (the entity is in front of the user)
    "gw.get_album_page",
    "gw.get_album_tracks",
    "gw.get_artist",
    "gw.get_artist_page",
    "gw.get_artist_discography_tabs",
    "gw.get_playlist_page",
    "gw.get_playlist_tracks",
    "gw.get_show_page",
    "gw.get_show_episodes",
    "gw.get_channels",
    "gw.get_channel",
    "gw.get_track_mix",
    "gw.get_artist_radio",
    "gw.search",
    "gw.search_music",
    "api.search",
    "api.search_track",
    "api.search_album",
    "api.search_artist",
    "api.search_playlist",
    "api.search_podcast",
    "api.advanced_search",
    "api.get_track",
    "api.get_album",
    "api.get_artist",
    "api.get_playlist",
    "api.get_artist_top",
    "api.get_artist_albums",
    "api.get_artist_related",
    "api.get_artist_radio",
    "api.get_album_tracks",
    "api.get_playlist_tracks",
    "api.get_podcast",
    "api.get_episode",
    "api.get_genre_artists",
    "api.get_chart",
    "api.get_chart_tracks",
    "api.get_chart_albums",
    "api.get_chart_artists",
    "api.get_chart_playlists",
    "api.get_editorial_releases",
    "api.get_editorial_genre_charts",
    "api.get_genres",
    "api.get_radio",
    "api.get_country_charts",
}

#: The one-off import of the account (Réglages → Compte Deezer) is the only
#: place the account is read, and only by these calls. It runs on a worker
#: thread, so it is driven on its own rather than attributed by route.
IMPORT_ENDPOINT = "webapi.my_accounts_import"
IMPORT_READS = {"gw.get_user_playlists", "gw.get_user_favorite_ids", "gw.get_playlist_tracks", "gw.get_tracks"}
#: The holder's own library (LIBRARY, plan multi-provider §15): the import's
#: reads plus the profile page's tabs (favourite artists and albums).
LIBRARY_READS = IMPORT_READS | {"gw.get_user_profile_page"}
#: The calls that read the person's ACCOUNT: their lists and the tabs of their
#: profile. ``gw.get_user_data`` is not one of them — it is the stream's own
#: record and ``test_the_account_is_never_read_or_written`` already exempts it
#: (``get_user_(?!data)``) — so a worker resolving sound may still ask for it.
ACCOUNT_READS = {"gw.get_user_playlists", "gw.get_user_favorite_ids", "gw.get_user_profile_page"}

_SAMPLE = {
    "int": "1",
    "string": "1",
    "path": "x",
    "uuid": "00000000-0000-0000-0000-000000000001",
}
_SKIP_ENDPOINTS = re.compile(r"logout|static")


class Spy:
    """Anything asked of it is a call: recorded, answered with an empty page."""

    def __init__(self, calls, prefix="", where=None, threads=None):
        self._calls = calls
        self._prefix = prefix
        self._where = where if where is not None else [""]
        self._threads = threads if threads is not None else []

    def __getattr__(self, name):
        if name.startswith("__"):
            raise AttributeError(name)
        if name in ("gw", "api"):
            return Spy(self._calls, name + ".", self._where, self._threads)
        if name in ("current_user",):
            return {"id": 42, "name": "tester", "can_stream_lossless": True}
        if name == "close":  # releasing the sockets asks Deezer nothing
            return lambda: None
        full = self._prefix + name

        def call(*args, **kwargs):
            self._calls.append((self._where[0], full))
            self._threads.append(threading.get_ident())
            return {"data": [], "results": {}}

        return call


class DeezerGuardTestCase(_AppCase):
    def setUp(self):
        super().setUp()
        no_network(self)
        self.make_track("1", "One")
        self.calls = []
        self.threads = []
        self.spy = Spy(self.calls, threads=self.threads)
        # The spy is the only client there is: nothing can log in for real,
        # whatever a route does to the session (a new ARL, a failed resolve).
        self.app.deezer._dz = self.spy
        self.app.deezer.relogin = lambda: self.spy
        patcher = mock.patch.object(DeezerProvider, "dz", property(lambda _self: self.spy))
        patcher.start()
        self.addCleanup(patcher.stop)

    def _visit(self, skip_import=True):
        visited = 0
        for rule in self.app.url_map.iter_rules():
            if not rule.rule.startswith("/api/") or _SKIP_ENDPOINTS.search(rule.endpoint):
                continue
            if skip_import and rule.endpoint == IMPORT_ENDPOINT:
                continue
            path = rule.rule
            for arg, conv in rule._converters.items():
                kind = getattr(conv, "regex", "")
                sample = _SAMPLE["uuid"] if "uuid" in arg or "uid" in arg else (
                    _SAMPLE["int"] if type(conv).__name__ == "IntegerConverter" else _SAMPLE["string"]
                )
                path = path.replace("<%s:%s>" % (type(conv).__name__, arg), sample)
                path = re.sub(r"<(?:[a-z]+:)?%s>" % re.escape(arg), sample, path)
            for method in sorted(rule.methods - {"HEAD", "OPTIONS"}):
                visited += 1
                self.spy._where[0] = rule.endpoint
                kwargs = {"json": {}} if method in ("POST", "PUT", "PATCH", "DELETE") else {}
                self.client.open(path, method=method, **kwargs)
        return visited

    def test_every_route_only_asks_deezer_what_is_allowed(self):
        visited = self._visit()
        self.assertGreater(visited, 150, "the walk should reach the whole API")
        self.assertEqual(sorted({(w, c) for w, c in self.calls if c not in ALLOWED}), [])

    def test_the_account_is_never_read_or_written(self):
        self._visit()
        account = re.compile(
            r"favorite|playlists?$|get_user_(?!data)|flow|smart|listen|bookmark|module|recommend|"
            r"(create|edit|delete|add|remove)_"
        )
        offending = [c for _w, c in set(self.calls) if "." in c and account.search(c.split(".", 1)[1])]
        # a playlist PAGE is the catalogue; a user's playlists are the account.
        offending = [c for c in offending if not c.endswith(("_page", "_tracks", "_playlist"))]
        self.assertEqual(sorted(offending), [])

    def test_the_account_import_is_the_only_reader_of_the_account(self):
        # Mes comptes (libraryimport) on the server's account: what it may read
        # of the account is its lists, and the records of what it imports.
        from neezer import access, libraryimport
        from neezer.db import ProviderAccount, User

        row = access.ensure_server_account(owner=User.select().first().id)
        ProviderAccount.update(user=User.select().first().id).where(ProviderAccount.id == row.id).execute()
        # (the spy answers every call with the same empty page, which the
        # playlists' listing does not take for a list: the run ends there)
        me = threading.get_ident()
        libraryimport.run(self.app, row.id, kinds=list(libraryimport.KINDS))
        mine = {name for (_w, name), t in zip(self.calls, self.threads) if t == me}
        elsewhere = {name for (_w, name), t in zip(self.calls, self.threads) if t != me}
        # The import runs on THIS thread (libraryimport.run is synchronous), so
        # the calls it made are its own, and they are the lists plus the records.
        self.assertLessEqual(mine, LIBRARY_READS)
        self.assertLessEqual({"gw.get_user_favorite_ids", "gw.get_user_playlists"}, mine)
        # Every other call heard in this window belongs to another worker: the
        # app's boot starts `credits-resume` (neezer/web.py:93), which sleeps
        # 45 s and then backfills the library's credits —
        # `_Backfill._answers` -> `provider.get_tracks` -> `gw.get_tracks_data`
        # (neezer/deezer/provider.py:725) — and a partest batch outlives that
        # delay. `DeezerProvider.dz` is patched on the CLASS here, so a worker
        # left by an earlier test reports into this spy: measured on CI run
        # 43990956743 (job Python 3.13, the only failure) with
        # `gw.get_tracks_data` on another thread, and the same job logged
        # "Credits backfill crashed ... Cannot use uninitialized Proxy" — the
        # worker outliving its own database. Such a worker may do what a route
        # may (ALLOWED, where that read is: it is a catalogue fact about the
        # holder's own titles, not the account), minus reading the account:
        # that promise is what this test exists for, so it holds for the whole
        # window, whatever the thread.
        self.assertLessEqual(elsewhere, ALLOWED - ACCOUNT_READS)

    def test_the_things_the_user_does_stay_on_this_server(self):
        track = Track.select().first()
        self.client.post("/api/favorite", json={"deezer_id": str(track.id), "on": True})
        self.client.post("/api/favorite", json={"deezer_id": str(track.id), "on": False})
        pl = self.client.post("/api/playlists", json={"title": "Mine", "tracks": [str(track.id)]}).get_json()
        self.client.post("/api/listen", json={"deezer_id": str(track.id), "listened": 60})
        self.client.delete("/api/playlist/" + pl["id"])
        mine = [
            call
            for call, thread in zip(self.calls, self.threads)
            if thread == threading.get_ident()
        ]
        self.assertEqual(mine, [])


#: What each provider's adapter may ask its service (lot B). Deezer's list is
#: ``ALLOWED`` above, call for call; YouTube's are the three functions of
#: ``deezer/youtube.py`` that search, download or fetch art.
PROVIDER_ALLOWED = {
    "deezer": ALLOWED,
    "youtube": {"search", "download_audio", "fetch_thumbnail", "recall"},
}
WRITE_WORDS = re.compile(
    r"favorite|star|love|follow|create|edit|delete|remove|add_|set_|push|sync_to|rate|scrobble|listen|bookmark",
    re.I,
)


class ProviderGuardTestCase(unittest.TestCase):
    """The detachment holds for every provider, not only Deezer: the interface
    has no way to write to an account, and each adapter, driven through every
    method, only makes the calls its list allows."""

    def test_the_interface_has_no_way_to_write_to_an_account(self):
        from neezer.providers import base

        names = [n for n in dir(base.Provider) if not n.startswith("_")]
        self.assertEqual([n for n in names if WRITE_WORDS.search(n)], [])
        for caps in base.METHODS.values():
            self.assertEqual([m for m in caps if WRITE_WORDS.search(m)], [])

    def _drive(self, adapter):
        """Call every method of every capability the adapter declares."""
        from neezer.providers import base

        calls = []
        for cap in adapter.capabilities:
            optional = ("open_stream", "fetch_cover") if cap == base.AUDIO else ()
            for name in base.METHODS[cap] + optional:
                if name == "library":
                    calls += [(name, (kind,)) for kind in ("tracks", "albums", "artists", "playlists", "shows")]
                elif name == "info":
                    calls += [(name, (f, {"ref": "1", "isrc": "FRZ111111111", "title": "t", "artist": "a"}))
                              for f in ("track_info", "artist_info", "album_info", "lyrics")]
                else:
                    calls.append((name, None))
        for name, given in calls:
            if True:
                method = getattr(adapter, name)
                args = given or {
                    "search": ("q",), "search_shows": ("q",),
                    "parse_link": ("https://www.deezer.com/album/1",),
                    "fetch": ("1", {"fmt": "flac"}, "/nonexistent/x"),
                    "open_stream": ("1", {"fmt": "flac"}),
                    "account": (), "import_account": (),
                }.get(name, ("1",))
                try:
                    out = method(*args)
                    if hasattr(out, "__next__"):
                        list(out)
                except Exception:
                    pass  # the spy answers nothing useful; only the calls matter

    def test_the_deezer_adapter_only_makes_allowed_calls(self):
        from neezer.providers.deezer import DeezerAdapter

        calls = []
        spy = Spy(calls)
        provider = DeezerProvider("arl", "/nonexistent", "FLAC")
        provider._dz = spy
        provider.relogin = lambda: spy
        with mock.patch.object(DeezerProvider, "dz", property(lambda _self: spy)):
            self._drive(DeezerAdapter(lambda: provider))
        heard = {c for _w, c in calls}
        self.assertTrue(heard, "the walk should reach Deezer")
        self.assertLessEqual(heard, PROVIDER_ALLOWED["deezer"] | LIBRARY_READS)
        # the account is read only by import_account, with the import's own
        # calls, and by the holder's own library (plan §15: read only, served
        # to the holder), which adds the profile page's tabs
        account_calls = {c for c in heard if re.search(r"user_|favorite", c)}
        self.assertLessEqual(account_calls, LIBRARY_READS | {"gw.get_user_data"})
        self.assertIn("gw.get_user_profile_page", heard)

    def test_the_youtube_adapter_only_makes_allowed_calls(self):
        from neezer.deezer import youtube as yt
        from neezer.providers.youtube import YoutubeAdapter

        heard = []

        def spy(name):
            def call(*args, **kwargs):
                heard.append(name)
                raise yt.YoutubeError("spy")

            return call

        with mock.patch.object(yt, "installed", return_value=True), mock.patch.multiple(
            yt, search=spy("search"), download_audio=spy("download_audio"),
            fetch_thumbnail=spy("fetch_thumbnail"), recall=spy("recall"),
        ):
            adapter = YoutubeAdapter()
            adapter.switch = lambda: True
            self._drive(adapter)
        self.assertTrue(heard)
        self.assertLessEqual(set(heard), PROVIDER_ALLOWED["youtube"])


class SpyTestCase(unittest.TestCase):
    def test_the_spy_hears_a_call_and_an_unknown_one_is_not_allowed(self):
        calls = []
        Spy(calls).gw.add_song_to_favorites("1")
        Spy(calls).api.get_user_flow(1)
        self.assertEqual([c for _w, c in calls], ["gw.add_song_to_favorites", "api.get_user_flow"])
        self.assertNotIn(calls[0][1], ALLOWED)


if __name__ == "__main__":
    unittest.main()
