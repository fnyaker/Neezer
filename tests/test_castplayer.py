# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The player of a screen (neezer/webui/castplayer.py) does what the web store
does with the same verbs (webapp/src/lib/stores.js)."""

import json
import unittest

from neezer.webui.castplayer import MAX_QUEUE, CastPlayer


def rows(n, first=1):
    return [{"deezer_id": str(i), "title": f"T{i}", "duration": 100} for i in range(first, first + n)]


class CastPlayerTestCase(unittest.TestCase):
    def setUp(self):
        self.p = CastPlayer()
        self.t = 1000.0

    def do(self, op, **a):
        self.p.command(op, a, self.t)

    def ids(self):
        return [x["deezer_id"] for x in self.p.queue]

    def at(self):
        return self.p.track and self.p.track["deezer_id"]

    def test_a_queue_plays_from_the_title_asked_for(self):
        self.do("play_queue", tracks=rows(4), start=2, context={"kind": "album"})
        self.assertEqual((self.at(), self.p.playing, self.p.context), ("3", True, {"kind": "album"}))
        self.do("next")
        self.assertEqual(self.at(), "4")
        run = self.p.run
        self.do("next")  # the end: nothing moves
        self.assertEqual((self.at(), self.p.run), ("4", run))

    def test_the_position_runs_only_while_sound_comes_out(self):
        self.do("play_queue", tracks=rows(2), start=0)
        self.t += 5
        self.assertEqual(self.p.position(self.t), 0)  # still loading
        self.p.anchor(1.0, self.t, True)
        self.t += 10
        self.assertEqual(self.p.position(self.t), 11)
        self.do("pause")
        self.t += 60
        self.assertEqual(self.p.position(self.t), 11)
        self.do("play")
        self.p.anchor(11, self.t, True)
        self.t += 500
        self.assertEqual(self.p.position(self.t), 100)  # never past the end

    def test_previous_restarts_after_three_seconds(self):
        self.do("play_queue", tracks=rows(3), start=1)
        self.p.anchor(10, self.t, True)
        self.do("prev")
        self.assertEqual((self.at(), self.p.position(self.t)), ("2", 0))
        self.do("prev")
        self.assertEqual(self.at(), "1")

    def test_shuffle_keeps_the_title_and_comes_back_to_its_order(self):
        self.do("play_queue", tracks=rows(30), start=9)
        run = self.p.run
        self.do("shuffle")
        self.assertEqual((self.p.index, self.at(), self.p.run), (0, "10", run))
        self.assertNotEqual(self.ids(), [str(i) for i in range(1, 31)])
        self.do("shuffle")
        self.assertEqual((self.ids(), self.p.index), ([str(i) for i in range(1, 31)], 9))

    def test_a_queue_started_while_shuffled_is_shuffled(self):
        self.do("shuffle")
        self.do("play_queue", tracks=rows(20), start=4)
        self.assertEqual((self.p.index, self.at()), (0, "5"))
        self.assertEqual(sorted(self.ids(), key=int), [str(i) for i in range(1, 21)])

    def test_the_queue_is_edited_around_the_title(self):
        self.do("play_queue", tracks=rows(5), start=2)
        self.do("remove", i=0, id="1")
        self.assertEqual((self.ids(), self.at()), (["2", "3", "4", "5"], "3"))
        self.do("move", i=3, id="5", to=0)
        self.assertEqual((self.ids(), self.at()), (["5", "2", "3", "4"], "3"))
        self.do("play_next", tracks=rows(1, 50))
        self.assertEqual(self.ids(), ["5", "2", "3", "50", "4"])
        self.do("add", tracks=rows(1, 60))
        self.do("remove", i=2, id="3")  # the one that plays: the next one starts
        self.assertEqual((self.at(), self.p.playing), ("50", True))
        self.do("clear")
        self.assertEqual(self.ids(), ["5", "2", "50"])

    def test_a_stale_index_finds_the_title_it_meant(self):
        self.do("play_queue", tracks=rows(5), start=0)
        self.do("remove", i=4, id="2")
        self.assertEqual(self.ids(), ["1", "3", "4", "5"])
        self.do("jump", i=0, id="404")
        self.assertEqual(self.at(), "1")

    def test_repeat(self):
        self.do("play_queue", tracks=rows(2), start=1)
        self.do("repeat")
        self.assertEqual([x["deezer_id"] for x in self.p.upcoming(3)], ["1"])
        self.p.ended(self.t)
        self.assertEqual(self.at(), "1")
        self.do("repeat")
        run = self.p.run
        self.p.ended(self.t)
        self.assertEqual((self.at(), self.p.run), ("1", run + 1))
        self.do("repeat")
        self.p.ended(self.t)
        self.p.ended(self.t)
        self.assertEqual((self.at(), self.p.playing), ("2", False))

    def test_a_huge_queue_is_kept_around_the_title(self):
        self.do("play_queue", tracks=rows(4000), start=3000)
        self.assertEqual((len(self.p.queue), self.at()), (MAX_QUEUE, "3001"))
        self.do("add", tracks=rows(5))
        self.assertEqual(len(self.p.queue), MAX_QUEUE)

    def test_it_survives_a_restart(self):
        self.do("play_queue", tracks=rows(3), start=1)
        self.p.anchor(42, self.t, True)
        self.t += 3
        saved = json.loads(json.dumps(self.p.dump(self.t)))
        self.assertEqual(self.p.position(self.t + 1), 46)  # saving stops nothing
        again = CastPlayer()
        again.load(saved)
        self.assertEqual((again.track["deezer_id"], again.position(9.0), again.run), ("2", 45, self.p.run))


if __name__ == "__main__":
    unittest.main()
