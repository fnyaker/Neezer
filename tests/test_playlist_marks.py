# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Where a person stopped in a playlist, and a playlist shuffled for good.

What is held here: the bookmark follows ``/api/listen`` with no request of its
own, the latest device wins, nobody reads or moves somebody else's, a title that
left the library leaves its place; a shuffle is one request and a fixed number of
statements whatever the length, and its undo gives the exact former order back,
a private upload the editor cannot see included.
"""

import datetime
import unittest

from neezer.db import Playlist, PlaylistMark, PlaylistTrack, Track, now

from .test_deezer import count_statements
from .test_playlist_collab_core import _CollabCase


class _MarksCase(_CollabCase):
    def setUp(self):
        super().setUp()
        self.pl = self._playlist()
        self.tracks = [self._track(str(n), album=str(600 + n), title=f"T{n}") for n in range(1, 7)]
        self._fill(self.pl, self.tracks)

    def _resume(self, client=None, pl=None):
        rv = (client or self.client).get(f"/api/playlist/{(pl or self.pl).id}")
        return rv.get_json()["resume"]

    def _put(self, client=None, **body):
        return (client or self.client).put(f"/api/playlist/{self.pl.id}/resume", json=body)

    def _listen(self, left, following, listened=200, client=None, **extra):
        body = {
            "id": str(left.id),
            "next_id": str(following.id) if following is not None else None,
            "listened": listened,
            "context": {"kind": "playlist", "id": str(self.pl.id)},
            **extra,
        }
        rv = (client or self.client).post("/api/listen", json=body)
        self.assertEqual(rv.status_code, 204)


class BookmarkTestCase(_MarksCase):
    def test_a_listen_moves_it_to_the_title_that_follows(self):
        self.assertIsNone(self._resume())
        self._listen(self.tracks[1], self.tracks[2])
        mark = self._resume()
        self.assertEqual((mark["id"], mark["place"], mark["position"]), (str(self.tracks[2].id), 2, 0))

    def test_shuffle_another_context_and_a_queued_title_leave_it_alone(self):
        self._listen(self.tracks[1], self.tracks[2])
        self._listen(self.tracks[2], self.tracks[5], shuffle=True)
        self._listen(self.tracks[2], self.tracks[5], context={"kind": "favorites", "id": None})
        self._listen(self.tracks[2], self._track("99", album="699"))
        self.assertEqual(self._resume()["place"], 2)

    def test_the_last_title_heard_through_ends_it_and_a_left_one_does_not(self):
        other = self._track("99", album="699")
        self._put(id=str(self.tracks[5].id), place=5, position=80)
        self._listen(self.tracks[5], other, listened=80)
        self.assertEqual((self._resume()["place"], self._resume()["position"]), (5, 80))
        self._listen(self.tracks[5], other, listened=199)
        mark = self._resume()
        self.assertEqual((mark["id"], mark["place"]), (None, 6))  # past the end: it starts again

    def test_a_title_held_twice_goes_to_the_next_copy(self):
        PlaylistTrack.create(playlist=self.pl, track=self.tracks[0], index=6)
        self._put(id=str(self.tracks[5].id), place=5, position=0)
        self._listen(self.tracks[5], self.tracks[0])
        self.assertEqual(self._resume()["place"], 6)

    def test_the_listen_sent_behind_keeps_the_second_a_pause_wrote(self):
        self._put(id=str(self.tracks[2].id), place=2, position=41)
        self._listen(self.tracks[1], self.tracks[2])
        self.assertEqual(self._resume()["position"], 41)

    def test_the_listen_that_arrives_first_does_not_beat_the_second_heard_since(self):
        # Seen in webapp/test/playlist: the start of the title, told late, was
        # dated after the pause made in it, and the way back began at 0:00.
        self._listen(self.tracks[1], self.tracks[2])
        mark = self._put(id=str(self.tracks[2].id), place=2, position=95, age=3)
        self.assertEqual(mark.get_json()["resume"]["position"], 95)
        self.assertEqual(self._resume()["position"], 95)

    def test_the_latest_wins_and_the_loser_is_told(self):
        self._put(id=str(self.tracks[4].id), place=4, position=30)
        late = self._put(id=str(self.tracks[1].id), place=1, position=10, age=3600)
        self.assertEqual(late.get_json()["resume"]["place"], 4)
        self.assertEqual(self._resume()["place"], 4)
        PlaylistMark.update(updated=now() - datetime.timedelta(days=2)).execute()
        late = self._put(id=str(self.tracks[1].id), place=1, position=10, age=3600)
        self.assertEqual(late.get_json()["resume"]["place"], 1)

    def test_each_person_has_their_own_and_a_stranger_none(self):
        self._join(self.pl, self.bob, "viewer")
        self._put(id=str(self.tracks[4].id), place=4, position=30)
        self.assertIsNone(self._resume(self.bob_client))
        self.assertEqual(self._put(self.bob_client, id=str(self.tracks[1].id), place=1).status_code, 200)
        self.assertEqual(self._resume(self.bob_client)["place"], 1)
        self.assertEqual(self._resume()["place"], 4)
        self.assertEqual(self._put(self.chloe_client, id=str(self.tracks[1].id), place=1).status_code, 404)
        self._listen(self.tracks[1], self.tracks[2], client=self.chloe_client)
        self.assertEqual(PlaylistMark.select().count(), 2)

    def test_a_queue_that_titles_were_put_into_still_names_the_right_place(self):
        mark = self._put(id=str(self.tracks[3].id), place=5, position=50).get_json()["resume"]
        self.assertEqual((mark["id"], mark["place"], mark["position"]), (str(self.tracks[3].id), 3, 50))

    def test_a_title_that_is_not_the_lists_is_only_a_place(self):
        other = self._track("99", album="699")
        mark = self._put(id=str(other.id), place=3, position=50).get_json()["resume"]
        self.assertEqual((mark["id"], mark["place"], mark["position"]), (None, 3, 0))

    def test_nonsense_is_refused(self):
        for body in (
            {}, {"place": "x"}, {"place": 1, "position": -4}, {"place": 1, "position": "nan"},
            {"place": 1, "age": -1}, {"place": 1, "age": 1e12}, {"place": 1, "id": "../x"},
        ):
            self.assertEqual(self._put(**body).status_code, 400, body)
        self.assertEqual(PlaylistMark.select().count(), 0)

    def test_a_deleted_title_leaves_its_place_and_a_deleted_playlist_nothing(self):
        self._put(id=str(self.tracks[3].id), place=3, position=50)
        PlaylistTrack.delete().where(PlaylistTrack.track == self.tracks[3]).execute()
        Track.get_by_id(self.tracks[3].id).delete_instance(recursive=True)
        mark = self._resume()
        self.assertEqual((mark["id"], mark["place"]), (None, 3))
        self.assertEqual(self.client.delete(f"/api/playlist/{self.pl.id}").status_code, 200)
        self.assertEqual(PlaylistMark.select().count(), 0)


class ShuffleTestCase(_MarksCase):
    def _shuffle(self, client=None, **body):
        return (client or self.client).post(f"/api/playlist/{self.pl.id}/shuffle", json=body)

    def _stored(self):
        return [
            str(tid) for (tid,) in PlaylistTrack.select(PlaylistTrack.track)
            .where(PlaylistTrack.playlist == self.pl).order_by(PlaylistTrack.index).tuples()
        ]

    def _many(self, count):
        """A playlist of ``count`` rows over the six titles: length is what costs."""
        PlaylistTrack.delete().where(PlaylistTrack.playlist == self.pl).execute()
        rows = [(self.pl.id, self.tracks[i % 6].id, i) for i in range(count)]
        for i in range(0, count, 300):
            PlaylistTrack.insert_many(
                rows[i : i + 300], fields=(PlaylistTrack.playlist, PlaylistTrack.track, PlaylistTrack.index)
            ).execute()

    def test_the_stored_order_changes_and_the_answer_says_how(self):
        before = self._stored()
        out = self._shuffle(version=1).get_json()
        after = self._stored()
        self.assertNotEqual(after, before)
        self.assertEqual(after, [before[old] for old in out["order"]])
        self.assertEqual(out["version"], 2)
        self.assertEqual(Playlist.get_by_id(self.pl.id).version, 2)

    def test_the_undo_gives_the_exact_order_back(self):
        self._many(8000)
        before = self._stored()
        first = self._shuffle(version=1).get_json()
        self.assertNotEqual(self._stored(), before)
        undone = self._shuffle(version=2, undo=first["undo"]).get_json()
        self.assertEqual(self._stored(), before)
        self.assertNotIn("undo", undone)

    def test_the_cost_does_not_follow_the_length_but_for_the_insert_chunks(self):
        counts = {}
        for size in (300, 8000):
            self._many(size)
            version = Playlist.get_by_id(self.pl.id).version
            with count_statements() as counted:
                self.assertEqual(self._shuffle(version=version).status_code, 200)
            counts[size] = sum(counted.values())
        # 27 INSERTs of 300 rows against 1, and nothing else follows the length.
        self.assertEqual(counts[8000] - counts[300], 26, counts)

    def test_only_who_may_edit_and_only_on_the_version_they_saw(self):
        self._join(self.pl, self.bob, "editor")
        self._join(self.pl, self.chloe, "viewer")
        before = self._stored()
        self.assertEqual(self._shuffle(self.chloe_client, version=1).status_code, 403)
        self.assertEqual(self._shuffle(self.dave_client, version=1).status_code, 404)
        self.assertEqual(self._shuffle(version=7).status_code, 409)
        for body in ({}, {"version": 1, "undo": "x"}, {"version": 1, "undo": -1}, {"version": 1, "undo": True}):
            self.assertEqual(self._shuffle(**body).status_code, 400, body)
        self.assertEqual(self._stored(), before)
        self.assertEqual(self._shuffle(self.bob_client, version=1).status_code, 200)

    def test_an_upload_the_editor_cannot_see_keeps_its_place(self):
        self._join(self.pl, self.bob, "editor")
        self._private(self.tracks[2], self.chloe)
        out = self._shuffle(self.bob_client, version=1).get_json()
        self.assertEqual(len(out["order"]), 5)
        self.assertEqual(self._stored()[2], str(self.tracks[2].id))
        self.assertEqual(len(self._stored()), 6)

    def test_a_new_order_is_heard_from_its_first_title(self):
        self._join(self.pl, self.bob, "viewer")
        self._put(id=str(self.tracks[4].id), place=4, position=30)
        self._put(self.bob_client, id=str(self.tracks[1].id), place=1, position=9)
        self._shuffle(version=1)
        self.assertIsNone(self._resume())
        self.assertEqual(self._resume(self.bob_client)["id"], str(self.tracks[1].id))

    def test_rows_that_share_an_index_are_all_kept(self):
        PlaylistTrack.update(index=0).where(PlaylistTrack.playlist == self.pl).execute()
        before = sorted(self._stored())
        self._shuffle(version=1)
        self.assertEqual(sorted(self._stored()), before)

    def test_an_order_of_8000_ids_is_accepted(self):
        self._many(8000)
        order = [str(self.tracks[i % 6].id) for i in range(8000)][::-1]
        rv = self.client.put(f"/api/playlist/{self.pl.id}/order", json={"tracks": order, "version": 1})
        self.assertEqual(rv.status_code, 200, rv.get_json())
        self.assertEqual(self._stored(), order)


class PutBackTestCase(_MarksCase):
    """« Retirer de la playlist », then « Annuler »."""

    def _ids(self, client=None):
        return [t["id"] for t in self._titles(client or self.client, self.pl, as_json=True)["tracks"]]

    def _back(self, index, at, client=None):
        client = client or self.client
        before = self._ids(client)
        version = Playlist.get_by_id(self.pl.id).version
        url = f"/api/playlist/{self.pl.id}/tracks"
        rv = client.delete(url, json={"indexes": [index], "version": version})
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(len(self._ids(client)), len(before) - 1)
        rv = client.post(url, json={"tracks": [before[index]], "version": version + 1, "at": at})
        return rv, before, self._ids(client)

    def test_the_title_comes_back_to_its_place(self):
        for index in (0, 2, 5):
            rv, before, after = self._back(index, index)
            self.assertEqual(rv.status_code, 200)
            self.assertEqual(after, before)

    def test_past_the_end_it_goes_last_and_nonsense_is_refused(self):
        _rv, before, after = self._back(1, 99)
        self.assertEqual(after, before[:1] + before[2:] + [before[1]])
        for at in (-1, "2", True, 1.5):
            rv, _before, _after = self._back(0, at)
            self.assertEqual(rv.status_code, 400, at)

    def test_the_place_is_the_one_the_editor_sees(self):
        self._join(self.pl, self.bob, "editor")
        self._private(self.tracks[1], self.chloe)
        rv, before, after = self._back(2, 2, self.bob_client)
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(after, before)
        self.assertEqual(self._ids(self.client)[1], str(self.tracks[1].id))


if __name__ == "__main__":
    unittest.main()
