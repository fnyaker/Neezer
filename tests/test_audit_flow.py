# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Audit: "Plus comme ça" never offers somebody else's private upload, a
dislike saved while a Flow is being built is not lost for two minutes, and
the default sounds go to the most specific genre that names them."""

import os
import random
import threading
import unittest
from unittest import mock

from neezer import discover, dislikes
from neezer.db import Track, TrackDislike, TrackNeighbor, User, now
from neezer.deezer import genre_tree, major_tracks
from neezer.deezer import references as refs
from neezer.managers.user import UserManager

from .test_radio_mix import _Graph


class PrivateNeighbourTestCase(_Graph):
    def setUp(self):
        super().setUp()
        self.bob = UserManager.add("bobby", "B0bby1", admin=False)
        X = self.rows["X"]
        self.liked = X[0]
        # Alice's private upload sounds almost exactly like the liked title.
        self.private = Track.create(
            disc=1, number=1, title="Private demo", duration=200, has_art=False,
            album=X[1].album, artist=X[1].artist, bitrate=0,
            path=os.path.join(self.archive, "private.flac"), last_modification=1,
            root_folder=self.root, folder=self.root, owner=self.user,
        )
        TrackNeighbor.update(rank=TrackNeighbor.rank + 1).where(
            TrackNeighbor.track == self.liked.id
        ).execute()
        TrackNeighbor.create(track=self.liked, neighbor=self.private, score=0.99, rank=0)

    def _candidates(self, user):
        """The titles ``flow_next`` weighs for one "plus comme ça" session."""
        seen = set()
        real = discover.session_affinity

        def spy(anchors, track_ids):
            seen.update(track_ids)
            return real(anchors, track_ids)

        session = discover.Session(more=[self.liked.id])
        with mock.patch.object(discover, "session_affinity", spy):
            discover.flow_next(user, 0.4, session, n=3, sid="audit", rng=random.Random(1))
        return seen

    def test_another_members_upload_is_never_a_candidate(self):
        self.assertNotIn(self.private.id, self._candidates(self.bob))

    def test_its_owner_still_gets_it(self):
        owner = User.get(User.id == self.user.id)
        owner.admin = False
        self.assertIn(self.private.id, self._candidates(owner))


class DislikeRaceTestCase(_Graph):
    def test_a_dislike_saved_during_a_build_is_not_cached_away(self):
        bad = self.rows["X"][1]
        dislikes.invalidate(self.user)
        real = dislikes._build
        reading = threading.Event()

        def build_then_the_person_dislikes(user):
            built = real(user)  # read before the tap ...
            if not reading.is_set():
                reading.set()
                TrackDislike.insert(user=user, track=bad, created=now()).execute()
                dislikes.invalidate(user)  # ... which lands before it is stored
            return built

        dislikes._build = build_then_the_person_dislikes
        try:
            dislikes.load(self.user)
        finally:
            dislikes._build = real
        self.assertIn(bad.id, dislikes.load(self.user).excluded)


class DefaultSoundsTestCase(unittest.TestCase):
    def test_a_record_goes_to_the_most_specific_genre_that_names_it(self):
        parents = {}
        for child, parent, _w in genre_tree.TREE:
            parents.setdefault(child, []).append(parent)

        def ancestors(genre, seen=None):
            seen = set() if seen is None else seen
            for p in parents.get(genre, ()):
                if p not in seen:
                    seen.add(p)
                    ancestors(p, seen)
            return seen

        sounds = refs.default_sounds()
        tagged = {(refs.fold(a), refs.fold(t)): g for g, a, t in sounds}
        self.assertEqual(len(tagged), len(sounds), "a record is a default sound once")
        wrong = [
            (artist, title, tagged[(refs.fold(artist), refs.fold(title))], genre)
            for genre, pairs in refs.REFERENCES.items()
            for artist, title in pairs
            if tagged[(refs.fold(artist), refs.fold(title))] in ancestors(genre)
        ]
        self.assertEqual(wrong, [])
        self.assertEqual(tagged[(refs.fold("Headhunterz"), refs.fold("Dragonborn"))], "Euphoric hardstyle")
        # The hand-written sub-genre lists still come first.
        self.assertEqual(len(sounds), 2056)

    def test_the_two_pairs_that_could_never_match(self):
        self.assertIn(("TitoM", "Tshwala Bam"), major_tracks.MAJOR_TRACKS["Amapiano"])
        self.assertNotIn(("Tshwala Bam", "TitoM"), major_tracks.MAJOR_TRACKS["Amapiano"])
        house = major_tracks.MAJOR_TRACKS["House"]
        self.assertNotIn(("Chicago", "Love Can't Turn Around"), house)
        hit = {"id": 1, "title": "Love Can't Turn Around", "artist": {"name": "Farley \"Jackmaster\" Funk"}}
        self.assertTrue(any(refs.match(a, t, [hit]) for a, t in house if t.startswith("Love Can't")))
        hit = {"id": 2, "title": "Tshwala Bam", "artist": {"name": "TitoM"}, "contributors": [{"name": "Yuppe"}]}
        self.assertIsNotNone(refs.match("TitoM", "Tshwala Bam", [hit]))


class PickCostTestCase(unittest.TestCase):
    def test_the_band_is_a_set_built_once(self):
        import inspect

        source = inspect.getsource(discover.pick)
        self.assertNotIn("not in set(in_band)", source)
        self.assertNotIn("not in {it.key for it in others}", source)


if __name__ == "__main__":
    unittest.main()
