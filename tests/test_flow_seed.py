# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic API server.
#
# Distributed under terms of the GNU AGPLv3 license.

"""« Lancer en Flow » from a playlist or the favourites (neezer/flowseed.py):
the list's own titles first, a guest from time to time and only when it belongs
there, then more of the same once the list was heard."""

import itertools
import random
import unittest
from unittest import mock

from neezer import dislikes, flowseed
from neezer.db import Playlist, PlaylistTrack, StarredTrack, Track, TrackNeighbor, User
from neezer.managers.user import UserManager

from .test_flow_behaviour import CALM, _HardLibrary


class FlowSeedTestCase(_HardLibrary):
    def setUp(self):
        super().setUp()
        flowseed.forget()
        self.alice = User.get(User.name == "alice")

    def playlist(self, tracks, user=None):
        pl = Playlist.create(user=user or self.alice, name="Ma liste")
        for i, t in enumerate(tracks):
            PlaylistTrack.create(playlist=pl, track=t, index=i)
        return pl

    def play(self, source, steps, away=True, **body):
        """The player's own loop: one request a title, the queue sent back."""
        queue, heard, rows = [], [], []
        with mock.patch("neezer.webui.discover._source_away", return_value=away):
            for _ in range(steps):
                r = self.client.post("/api/flow/next", json={
                    "sid": "abc123", "d": 0.35, "n": 1, "from": str(source), "heard": heard[-40:],
                    "exclude": queue[-400:], **body})
                self.assertEqual(r.status_code, 200, r.get_data(as_text=True))
                got = r.get_json()["tracks"]
                if not got:
                    break
                row = got[0]
                ref = row.get("id") or row["deezer_id"]
                queue.append(str(ref))
                heard.append({"id": str(ref), "s": 200})
                rows.append(row)
        return rows

    def ids(self, rows):
        from neezer.webui import refs
        return [t.id for t in refs.resolve_tracks([str(r.get("id") or r["deezer_id"]) for r in rows])]

    def test_the_list_comes_first_and_a_guest_belongs(self):
        own = self.by_genre["Techno"][:40]
        mine = {t.id for t in own}
        got = self.ids(self.play(self.playlist(own).id, 44))
        self.assertEqual(len(got), 44)
        self.assertEqual(len(set(got)), 44, "a title came twice")
        self.assertEqual(set(got) & mine, mine, "a title of the list was never played")
        during = got[: max(i for i, t in enumerate(got) if t in mine) + 1]
        guests = [i for i, t in enumerate(during) if t not in mine]
        self.assertLessEqual(len(guests), len(during) // (flowseed.gap(0.35) + 1))
        for a, b in zip([-1] + guests, guests):
            self.assertGreater(b - a, flowseed.gap(0.35))
        seed = flowseed.of(self.alice, "playlist", Playlist.get().id, "abc123")
        for i in guests:
            self.assertGreaterEqual(seed.guests[during[i]][1], seed.bar)

    def test_it_is_not_a_shuffle(self):
        # Two sound corners in one list: what follows a title is mostly of its
        # own corner. The control is the same list shuffled.
        # Many artists on each side: with three, the space kept between two
        # titles of one artist makes it change corner by itself.
        def corner(genre):
            by = {}
            for t in self.by_genre[genre]:
                by.setdefault(t.artist_id, []).append(t)
            return [t for turn in itertools.zip_longest(*by.values()) for t in turn if t][:15]

        own = corner("Techno") + corner("Lo-fi")
        got = self.ids(self.play(self.playlist(own).id, 26))
        calm = [self.genre_of[t] in CALM for t in got]
        turns = sum(a != b for a, b in zip(calm, calm[1:]))
        control = []
        for s in range(200):
            x = [i < 15 for i in range(30)]
            random.Random(s).shuffle(x)
            control.append(sum(a != b for a, b in zip(x[:26], x[1:26])))
        self.assertLess(turns, sum(control) / len(control))

    def test_three_titles_go_on_in_the_same_style(self):
        own = self.by_genre["Lo-fi"][:3]
        got = self.ids(self.play(self.playlist(own).id, 12))
        self.assertEqual(set(got[:3]), {t.id for t in own})
        self.assertEqual(len(set(got)), 12)
        near = [t for t in got[3:] if self.genre_of[t] in CALM]
        self.assertGreaterEqual(len(near), 7, [self.genre_of[t] for t in got[3:]])

    def test_the_favourites(self):
        own = self.by_genre["House"][:8]
        for t in own:
            StarredTrack.create(user=self.alice, starred=t)
        got = self.ids(self.play("favorites", 6))
        self.assertLessEqual(set(got), {t.id for t in own})

    def test_with_no_source_only_what_is_on_disk_plays(self):
        own = self.by_genre["House"][:8]
        away = {t.id for t in own[:4]}
        Track.update(last_modification=0).where(Track.id.in_(list(away))).execute()
        pl = self.playlist(own)
        rows = self.play(pl.id, 10)
        self.assertFalse(away & set(self.ids(rows)))
        self.assertEqual(len(self.ids(rows)), 10, "every title is a library row")
        flowseed.forget()
        with_source = self.play(pl.id, 8, away=False, sid="other")
        self.assertTrue(away & set(self.ids(with_source)))

    def test_the_settings_and_the_dislikes_hold(self):
        own = self.by_genre["Techno"][:10] + self.by_genre["Lo-fi"][:10]
        pl = self.playlist(own)
        calm = self.ids(self.play(pl.id, 8, energy=0.3))
        self.assertEqual({self.genre_of[t] in CALM for t in calm}, {True})
        out = own[0].artist
        dislikes.set_artist_disliked(self.alice, True, artist=out)
        got = self.ids(self.play(pl.id, 25, sid="later"))
        self.assertNotIn(out.id, {t.artist_id for t in Track.select().where(Track.id.in_(got))})

    def test_settings_nothing_in_the_list_meets_leave_the_list(self):
        own = self.by_genre["Techno"][:10]
        pl = self.playlist(own)
        for sid, body in (("a", {"energy": 0.1}), ("b", {"styles": ["Jazz"]})):
            got = self.ids(self.play(pl.id, 5, sid=sid, **body))
            self.assertEqual(len(got), 5)
            self.assertLessEqual(set(got), {t.id for t in own}, body)

    def test_another_row_of_a_title_of_the_list_is_no_guest(self):
        own = self.by_genre["Techno"][:20]
        twin = next(t for t in self.by_genre["Techno"][20:] if t.artist_id in {o.artist_id for o in own})
        twice = next(o for o in own if o.artist_id == twin.artist_id)
        Track.update(title=twice.title).where(Track.id == twin.id).execute()
        TrackNeighbor.delete().where(TrackNeighbor.track == twin.id).execute()
        for k, o in enumerate(own):
            TrackNeighbor.create(track=twin.id, neighbor=o.id, score=0.99, rank=k)
            TrackNeighbor.insert(track=o.id, neighbor=twin.id, score=0.99, rank=49).on_conflict_replace().execute()
        seed = flowseed.of(self.alice, "playlist", self.playlist(own).id, "s")
        self.assertNotIn(twin.id, seed.guests)

    def test_a_playlist_of_somebody_else_is_unknown(self):
        bob = UserManager.add("bob", "B0b", admin=False)
        pl = self.playlist(self.by_genre["Techno"][:3], user=self.alice)
        client = self.app.test_client()
        client.post("/api/login", json={"username": "bob", "password": "B0b"})
        for source in (pl.id, "nope", "../x"):
            r = client.post("/api/flow/next", json={"sid": "a", "from": str(source)})
            self.assertEqual(r.status_code, 404)
        Track.update(owner=self.alice).where(Track.id == self.by_genre["Techno"][0].id).execute()
        shared = self.playlist(self.by_genre["Techno"][:3], user=bob)
        seed = flowseed.of(bob, "playlist", shared.id, "s")
        self.assertNotIn(self.by_genre["Techno"][0].id, seed.own)


if __name__ == "__main__":
    unittest.main()
