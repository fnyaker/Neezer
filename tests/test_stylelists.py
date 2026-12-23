# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The Explorer on a source that has no excerpt to listen to: what the playlists
named after a style agree on (``neezer/stylelists.py``)."""

import unittest
from unittest import mock

from neezer import access, catalogues, stylelists
from neezer.db import Meta, TrackAnalysis
from neezer.deezer import youtube as yt
from neezer.providers import ytcatalog
from neezer.providers.errors import NotFound, ProviderHeld, ProviderUnavailable
from neezer.webui import explorer as W

from .test_archiver import ServerCase


def hit(ref, title=None, artist=None):
    return {"ref": ref, "title": title or ref, "artists": [{"ref": "", "name": artist or f"by {ref}"}], "duration": 200}


def lists(*held):
    return [{"id": f"p{n}", "title": f"P{n}", "tracks": list(tracks)} for n, tracks in enumerate(held)]


def shown(got):
    return [[h["ref"] for h, _v in p["tracks"]] for p in got]


class Source:
    id = "maison"

    def __init__(self, named, fail=None):
        self.named, self.fail, self.asked = named, fail or {}, []

    def search_playlists(self, query, limit=20):
        self.asked.append(query)
        return [{"ref": t, "title": t} for t in self.named]

    def playlist_titles(self, ref):
        self.asked.append(ref)
        if ref in self.fail:
            raise self.fail[ref]
        return [dict(hit(ref + "1"), offers=[{}])]


class SweepTestCase(unittest.TestCase):
    def test_only_playlists_named_after_the_style_are_read_the_closest_name_first(self):
        """What YouTube Music answers to « House » (2026-12): the film and the
        girl group come before the music."""
        src = Source(["Home flipper techno", "House of Gucci (Soundtrack)", "Deep House 2027", "HOUSE MUSIC 2025 (Top 100)"])
        got = stylelists.sweep(src, "House")
        self.assertEqual([p["title"] for p in got],
                         ["HOUSE MUSIC 2025 (Top 100)", "Deep House 2027", "House of Gucci (Soundtrack)"])
        self.assertNotIn("offers", got[0]["tracks"][0])

    def test_a_label_of_two_words_is_named_by_either(self):
        src = Source(["PUR FUNK 1981", "Disco Funk 2026", "Disque d'or"])
        self.assertEqual(len(stylelists.sweep(src, "Disco / funk")), 2)
        self.assertEqual(src.asked[0], "Disco funk")

    def test_one_search_and_one_request_per_playlist(self):
        src, told = Source([f"House {n}" for n in range(20)]), []
        stylelists.sweep(src, "House", report=lambda _l, done, total: told.append((done, total)))
        self.assertEqual(len(src.asked), 1 + stylelists.LISTS)
        self.assertEqual(told, [(n, stylelists.LISTS) for n in range(stylelists.LISTS + 1)])

    def test_nobody_waits_any_more(self):
        src, turns = Source([f"House {n}" for n in range(9)]), iter([True, True, True, False])
        stylelists.sweep(src, "House", lambda: next(turns))
        self.assertEqual(len(src.asked), 3)

    def test_one_playlist_gone_costs_nothing_and_none_readable_is_an_outage(self):
        src = Source(["House 1", "House 2"], {"House 1": NotFound("x")})
        self.assertEqual([p["id"] for p in stylelists.sweep(src, "House")], ["House 2"])
        src.fail["House 2"] = ProviderUnavailable("down")
        with self.assertRaises(ProviderUnavailable):
            stylelists.sweep(src, "House")

    def test_a_source_that_asks_to_be_left_alone_is(self):
        src = Source(["House 1", "House 2"], {"House 1": ProviderHeld("429", retry_in=60)})
        with self.assertRaises(ProviderHeld):
            stylelists.sweep(src, "House")
        self.assertEqual(src.asked, ["House", "House 1"])


class YoutubePlaylistsTestCase(unittest.TestCase):
    def test_somebody_s_upload_is_no_title_and_a_page_is_one_request(self):
        """Its « artist » is a channel; and ``limit=100`` asked a second page as
        soon as one entry of the first could not be read."""
        asked = []

        class Client:
            def get_playlist(self, ref, limit=None):
                asked.append(limit)
                song = {"videoId": "aaaaaaaaaaa", "title": "One", "artists": [{"name": "Nova", "id": None}]}
                return {"tracks": [
                    dict(song, videoType="MUSIC_VIDEO_TYPE_ATV"),
                    dict(song, videoId="bbbbbbbbbbb", videoType="MUSIC_VIDEO_TYPE_UGC"),
                    dict(song, videoId=None, videoType=None),
                ]}

        yt.reset()
        self.addCleanup(yt.reset)
        with mock.patch.object(yt, "_client", Client):
            self.assertEqual([h["video_id"] for h in ytcatalog.playlist_titles("VLPLabcdefghij")], ["aaaaaaaaaaa"])
            with self.assertRaises(NotFound):
                ytcatalog.playlist_titles("../x")
        self.assertEqual(len(asked), 1)
        self.assertLess(asked[0], 100)


class RoutesTestCase(ServerCase):
    def setUp(self):
        super().setUp()
        for state in (W._inflight, W._budget, W._jobs):
            state.clear()
        catalogues.reset()
        self.addCleanup(catalogues.reset)
        access.set_grants("fake", "", "*", ["all"])
        access.invalidate()
        self.fakep.catalog = {r: {k: v for k, v in hit(r).items() if k != "ref"} for r in ("a", "b", "c", "d")}
        self.fakep.playlists = {
            "p1": {"title": "House 2026", "tracks": ["a", "b"]},
            "p2": {"title": "House mix", "tracks": ["c", "b"]},
        }

    def ask(self, level=3, method="post", **kw):
        args = {"json" if method == "post" else "query_string": {"style": "House", "level": level}}
        return getattr(self.client, method)("/api/explorer/discover", **args, **kw).get_json()

    def ready(self, level=3):
        self.ask(level)
        for thread in list(W._inflight.values()):
            thread.join()
        got = self.ask(level, "get")
        self.assertEqual(got["state"], "ready", got)
        return got

    def titles(self, body):
        return [[t["title"] for t in p["tracks"]] for p in body["playlists"] if not p.get("known")]

    def test_one_sweep_serves_every_level_and_everybody_and_survives_a_restart(self):
        got = self.ready()
        self.assertEqual(self.titles(got), [["b", "a"], ["c"]])  # the one both hold first
        self.assertNotIn("error", got)
        page = got["playlists"][0]
        self.assertEqual((page["nb_tracks"], "matched" in page), (2, False))  # nobody listened: no « vérifiés »
        calls = dict(self.fakep.calls)
        self.assertEqual((calls["search_playlists"], calls["get_playlist"]), (1, 2))
        W._inflight.clear()
        W._jobs.clear()
        for level in W.LEVELS:
            self.assertEqual(self.ask(level)["state"], "ready")
        self.assertEqual(dict(self.fakep.calls), calls)
        # A week later it is asked again.
        with mock.patch.object(stylelists, "KEPT", -1):
            self.assertEqual(self.ask(method="get")["state"], "idle")

    def test_what_is_found_plays_and_shows_its_cover(self):
        track = self.ready()["playlists"][0]["tracks"][0]
        self.assertEqual(self.client.get(track["album"]["cover"]).status_code, 200)
        r = self.client.post("/api/favorite", json={"id": track["deezer_id"]})
        self.assertEqual(r.status_code, 200)

    def test_what_a_person_dislikes_is_out_of_the_shared_answer(self):
        track = self.ready()["playlists"][0]["tracks"][0]
        self.client.post("/api/favorite", json={"id": track["deezer_id"]})
        r = self.client.post("/api/dislike", json={"id": track["deezer_id"], "on": True})
        self.assertEqual(r.status_code, 200, r.data)
        self.assertEqual(self.titles(self.ask()), [["a"], ["c"]])

    def test_an_outage_is_said_for_a_minute_and_condemns_nothing(self):
        self.fakep.go_down()
        got = self.ready()
        self.assertEqual((got["error"], got["playlists"]), ("provider", []))
        self.fakep.come_back()
        Meta.delete().where(Meta.key.startswith(W.CACHE_PREFIX)).execute()
        self.assertEqual(self.titles(self.ready()), [["b", "a"], ["c"]])

    def rank(self, level, *held):
        with self.app.app_context():
            return shown(stylelists.ranked("fake", "House", level, lists(*held)))

    def test_a_careful_level_wants_agreement_and_a_wide_one_takes_all(self):
        many = [hit(f"t{n}", artist="Nova") for n in range(stylelists.ENOUGH)]
        alone, stranger = hit("x", artist="Solo"), hit("y", artist="Gucci")
        held = (many + [alone], many, [stranger])
        together = [h["ref"] for h in many]
        self.assertEqual(self.rank(1, *held), [together])
        self.assertEqual(self.rank(4, *held), [together + ["x"]])  # its playlist agrees with another
        self.assertEqual(self.rank(5, *held), [together + ["x"], ["y"]])

    def test_too_few_agree_the_next_level_answers(self):
        self.assertEqual(self.rank(1, [hit("a")], [hit("b")]), [["a"], ["b"]])

    def test_our_own_analysis_decides_for_a_title_of_the_archive(self):
        good, bad, unsure = (self.row(r) for r in ("good", "bad", "unsure"))
        for track, style, conf in ((good, "Deep house", 0.9), (bad, "Jazz / acoustique", 0.9), (unsure, "Jazz / acoustique", 0.1)):
            TrackAnalysis.create(track=track, style=style, style_confidence=conf, version=1)
        voted = [hit("bad"), hit("unsure"), hit("v")]
        with self.app.app_context():
            got = stylelists.ranked("fake", "House", 5, lists(voted + [hit("good")], voted))
        self.assertEqual(shown(got), [["good", "unsure", "v"]])
        self.assertEqual(got[0]["tracks"][0][1], ("Deep house", 0.9))


if __name__ == "__main__":
    unittest.main()
