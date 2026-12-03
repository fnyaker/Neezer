# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic API server.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Does the Flow DISCOVER over a long session? (discover.flow_next)

A person who plays a few dozen titles in a loop opened the Flow for a working
day and heard the same titles over and over, in "Aventure" too. This plays
that day: ten hours, one title every four minutes (150 picks), heard through,
the session's ``heard`` list capped at 40 like the players send it, the pool
rebuilt every 15 minutes and the profile every pick, the clock moving.

The library: 8 loved artists whose 32 titles in heavy rotation were heard 40
times each over the last two weeks (plus a few lighter ones), 20 artists heard
now and then, 40 artists never heard (in the library: sound neighbours, related
artists, other genres), and the provider's related artists of each loved one,
most of them only in the catalogue (``ArtistTop``).

Numbers measured on this file (150 picks, mean of 3 seeds, ``NS_FLOW_DAY=1``
prints them), before → after the change that came with it. "known": titles
heard before the session; "loops": the 32 titles in heavy rotation; "repeats":
a title played twice in the ten hours; "new": an artist never heard before.

=====  ===========  ===========  ========  ===========  =========
level  known        loops        repeats   new          artists
=====  ===========  ===========  ========  ===========  =========
0      74 → 69 %    70 → 19 %    83 → 0    4 → 15 %     11 → 32
0.25   66 → 43 %    65 → 16 %    71 → 0    19 → 42 %    22 → 39
0.35   62 → 38 %    61 → 6 %     63 → 0    38 → 62 %    35 → 50
0.5    57 → 25 %    50 → 0 %     48 → 0    43 → 75 %    32 → 56
0.75   38 → 11 %    38 → 0 %     26 → 0    62 → 89 %    47 → 59
0.8    34 → 7 %     34 → 0 %     26 → 0    66 → 93 %    44 → 50
1      19 → 0 %     19 → 0 %     10 → 0    81 → 100 %   49 → 47
=====  ===========  ===========  ========  ===========  =========

Before, a person who loops a few dozen titles got them back six picks in ten
at the default level, each about three times a day: the known share fell in a
straight line from 80 % to 20 %, the known titles were drawn by raw affinity
(the loops twentyfold the rest), a title was spared for 3 h and the players
only send the last 40 heard.
"""

import datetime
import os
import random
import unittest
import unittest.mock

from neezer import db as dbmod
from neezer import discover
from neezer.db import (
    Album, Artist, ArtistLink, ArtistTop, ListenEvent, StarredArtist, Track,
    TrackAnalysis, TrackNeighbor, User,
)

from .test_detach_a import _AppCase

PICKS = 150
STEP = datetime.timedelta(minutes=4)
HEARD_MAX = 40


class _Clock:
    def __init__(self, at):
        self.at = at

    def __call__(self):
        return self.at


class _Day(_AppCase):
    #: What releases.py stores since it reads the least known artists too.
    DEEP = True

    def setUp(self):
        super().setUp()
        from neezer.deezer import library

        self.root = library.get_root_folder(self.archive)
        self.user = User.get(User.name == "alice")
        self.clock = _Clock(dbmod.now())
        rng = random.Random(11)
        n = [0]

        def artist(name, dz=None):
            return Artist.create(name=name, deezer_id=dz)

        def tracks(a, k, style):
            album = Album.create(name=f"{a.name} LP", artist=a)
            out = []
            for i in range(k):
                n[0] += 1
                t = Track.create(
                    disc=1, number=i + 1, title=f"{a.name} {i}", duration=240, has_art=False,
                    album=album, artist=a, bitrate=0,
                    path=os.path.join(self.archive, f"{n[0]}.flac"),
                    last_modification=1, root_folder=self.root, folder=self.root,
                )
                TrackAnalysis.create(track=t, style=style, version=5)
                out.append(t)
            return out

        events = []
        now = self.clock.at

        def heard(t, times, days):
            for _ in range(times):
                at = now - datetime.timedelta(hours=rng.uniform(0.5, 24 * days))
                events.append({"user": self.user.id, "track": t.id, "at": at,
                               "listened": 240, "outcome": 1})

        # 8 loved artists, 10 titles each: 4 in heavy rotation, 3 heard a
        # little, 3 never.
        self.heavy = set()
        self.loved = []
        loved_tracks = []
        for i in range(8):
            a = artist(f"Loved{i}", str(1000 + i))
            self.loved.append(a)
            rows = tracks(a, 10, "Frenchcore")
            loved_tracks += rows
            for t in rows[:4]:
                heard(t, 40, 14)
                self.heavy.add(t.id)
            for t in rows[4:7]:
                heard(t, 3, 60)
            if i < 3:
                StarredArtist.create(user=self.user, starred=a)
        # 20 artists heard now and then.
        for i in range(20):
            a = artist(f"Heard{i}")
            for t in tracks(a, 5, "Hardcore" if i % 2 else "Uptempo"):
                heard(t, rng.randint(1, 3), 90)
        # 40 artists never heard, in the library.
        styles = ["Hardcore", "Uptempo", "Techno", "House", "Jazz", "Classical", "Hardstyle", "Gabber"]
        unheard = []
        for i in range(40):
            a = artist(f"New{i}", str(5000 + i))
            unheard.append((a, tracks(a, 8, styles[i % len(styles)])))
        ListenEvent.insert_many(events).execute()
        # Sound neighbours: each heavy title sounds like two of the unheard
        # hardcore titles and like the other loved titles.
        hard = [t for a, rows in unheard if a.name in {f"New{j}" for j in range(0, 40, 8)} for t in rows]
        for t in loved_tracks[:40]:
            nbs = rng.sample(hard, 6) + rng.sample([o for o in loved_tracks if o.id != t.id], 6)
            for rank, nb in enumerate(nbs):
                TrackNeighbor.create(track=t, neighbor=nb, score=0.9 - 0.01 * rank, rank=rank)
        # Each loved artist: 20 related artists at the provider, the famous
        # first (the provider's order: 3 M fans down to 150 k), four little
        # known ones among them (2-9 k fans); 3 of the 20 in the library
        # (New*), the rest only in the catalogue. What releases.py stores: the
        # most played titles of the first five and (DEEP) of the five least
        # known further down, the similar artists of the two least known
        # (a second hop: 300 to 8 000 fans) and the titles of the three least
        # known of those.
        self.fans = {}
        with_fans = hasattr(ArtistLink, "fans")

        def link(src, ref, name, pos, fans):
            self.fans[ref] = fans
            extra = {"fans": fans} if with_fans else {}
            ArtistLink.create(provider="deezer", artist_ref=src, other_ref=ref, other_name=name,
                              score=round(1.0 - 0.6 * pos / 19, 4), pos=pos, **extra)

        def top(ref, name):
            for k in range(5):
                ArtistTop.create(provider="deezer", ref=f"{ref}{k:02d}", artist_ref=ref,
                                 artist_name=name, title=f"{name} hit {k}", duration=200, pos=k)

        for i, a in enumerate(self.loved):
            rels = []
            for pos in range(20):
                if pos in (2, 9, 15):
                    other = unheard[(i * 3 + pos) % 40][0]
                    ref, name = other.deezer_id, other.name
                else:
                    ref, name = str(20000 + i * 100 + pos), f"Rel{i}-{pos}"
                fans = (2_000 + 1_500 * (pos % 5)) if pos in (7, 11, 16, 18) else 3_000_000 // (pos + 1) ** 1.1
                link(a.deezer_id, ref, name, pos, int(fans))
                rels.append((ref, name, int(fans), pos))
            remote = [r for r in rels if not r[1].startswith("New")]
            chosen = [r for r in remote if r[3] < 5]
            if self.DEEP:
                chosen += sorted([r for r in remote if r[3] >= 5], key=lambda r: r[2])[:5]
            for ref, name, _f, _p in chosen:
                top(ref, name)
            if self.DEEP:
                for ref, name, _f, _p in sorted(remote, key=lambda r: r[2])[:2]:
                    hop = []
                    for pos in range(10):
                        href, hname = f"{ref}h{pos}", f"Hop{ref}-{pos}"
                        hfans = 300 + 800 * pos
                        link(ref, href, hname, pos, hfans)
                        hop.append((href, hname, hfans))
                    for href, hname, _f in sorted(hop, key=lambda r: r[2])[:3]:
                        top(href, hname)
        self.before = {e["track"] for e in events}
        self.heard_artists = {a for (a,) in Track.select(Track.artist).where(
            Track.id.in_(list(self.before))).tuples()}
        discover.invalidate()
        discover.forget_sessions()

    def day(self, level, seed=0, picks=PICKS):
        """Play ``picks`` titles of one Flow session; the measures."""
        start = self.clock.at
        heard = []
        played_keys = []
        out = []
        patches = [unittest.mock.patch(f"{m}.now", self.clock)
                   for m in ("neezer.db", "neezer.discover", "neezer.listening")]
        for p in patches:
            p.start()
        try:
            for i in range(picks):
                self.clock.at = start + STEP * i
                if i % 4 == 0:
                    discover.forget_sessions()
                discover.invalidate()
                session = discover.Session(heard=[(t, 1) for t in heard[-HEARD_MAX:]])
                got = discover.flow_next(self.user, level, session, n=2, sid=f"day{seed}",
                                         exclude=set(played_keys), recent=heard[-6:],
                                         rng=random.Random(f"{seed}:{i}"))
                self.assertTrue(got, f"nothing to play at pick {i}")
                c = got[0]
                out.append(c)
                if c.track is None:
                    # a catalogue title is archived when it plays: the next
                    # pool knows it as a library row; meanwhile the player's
                    # queue keeps it out
                    played_keys.append(c.key)
                else:
                    heard.append(c.track)
                    ListenEvent.create(user=self.user, track=c.track, at=self.clock.at,
                                       listened=240, outcome=1)
                    Track.update(last_play=self.clock.at).where(Track.id == c.track).execute()
        finally:
            for p in patches:
                p.stop()
            self.clock.at = start
            # the next day starts from the same history
            ListenEvent.delete().where(ListenEvent.at >= start).execute()
            Track.update(last_play=None).where(Track.last_play >= start).execute()
            discover.invalidate()
            discover.forget_sessions()
        keys = [c.key for c in out]
        artists = [c.artist for c in out]
        return {
            "known": sum(1 for c in out if c.track in self.before) / len(out),
            "loops": sum(1 for c in out if c.track in self.heavy) / len(out),
            "repeats": len(keys) - len(set(keys)),
            "new": sum(1 for c in out if c.artist not in self.heard_artists) / len(out),
            "artists": len(set(artists)),
            "catalogue": sum(1 for c in out if c.track is None) / len(out),
            # an artist fewer than 10 000 people follow on the provider
            "obscure": sum(1 for c in out if c.artist_ref and self.fans.get(c.artist_ref, 10**9) < 10_000)
            / len(out),
        }


def mean(runs):
    return {k: sum(r[k] for r in runs) / len(runs) for k in runs[0]}


class LongSessionTestCase(_Day):
    DEEP = os.environ.get("NS_FLOW_DEEP", "1") == "1"
    def measure(self, level, seeds=3):
        return mean([self.day(level, seed=s) for s in range(seeds)])

    def test_the_default_level_spares_the_loops_and_repeats_nothing(self):
        m = self.day(discover.DEFAULT_LEVEL)
        self.assertLessEqual(m["loops"], 0.12, m)    # 61 % before
        self.assertEqual(m["repeats"], 0, m)        # 63 before
        self.assertLessEqual(m["known"], 0.45, m)   # 62 % before
        self.assertGreaterEqual(m["new"], 0.5, m)   # 38 % before

    def test_aventure_is_new_artists_and_almost_nothing_known(self):
        m = self.day(0.8)  # the players' "Aventure"
        self.assertLessEqual(m["known"], 0.12, m)   # 34 % before
        self.assertLessEqual(m["loops"], 0.02, m)   # 34 % before
        self.assertEqual(m["repeats"], 0, m)        # 26 before
        self.assertGreaterEqual(m["new"], 0.85, m)  # 66 % before

    def test_aventure_reaches_the_little_known_artists(self):
        # measured, share of picks by an artist under 10 000 fans: 0 % with
        # the job's old data (the first five of each list) and the old
        # distances; 62 % with the new data and the old distances (fans
        # ignored, no second hop); 92 % now. The default level stays with
        # the known names: 0 %.
        m = self.day(0.8)
        self.assertGreaterEqual(m["obscure"], 0.8, m)
        self.assertGreaterEqual(m["artists"], 35, m)
        self.assertLessEqual(self.day(discover.DEFAULT_LEVEL, picks=60)["obscure"], 0.15)

    def test_prudent_still_plays_what_the_person_loves(self):
        m = self.day(0.0, picks=60)
        self.assertGreaterEqual(m["known"], 0.55, m)
        self.assertEqual(m["repeats"], 0, m)

    def test_the_curves(self):
        self.assertAlmostEqual(discover.known_share(0.0), 0.7)
        self.assertEqual(discover.known_share(1.0), 0.0)
        self.assertAlmostEqual(discover.known_share(0.75), 0.0875)
        shares = [discover.known_share(x / 10) for x in range(11)]
        self.assertEqual(shares, sorted(shares, reverse=True))
        self.assertAlmostEqual(discover.fatigue(0), 0.1)
        self.assertLess(discover.fatigue(3), 0.35)
        self.assertGreater(discover.fatigue(24), 0.75)
        self.assertGreater(discover.fatigue(72), 0.9)
        self.assertLess(discover.satiation(40, 0.8), discover.satiation(40, 0.0))
        self.assertGreater(discover.satiation(3, 0.8), 2 * discover.satiation(40, 0.8))

    @unittest.skipUnless(os.environ.get("NS_FLOW_DAY"), "prints the table; NS_FLOW_DAY=1")
    def test_print_the_table(self):
        for level in (0.0, 0.35, 0.5, 0.8, 1.0):
            m = self.measure(level)
            print(f"{level:4.2f} " + " ".join(f"{k} {v:6.3f}" for k, v in m.items()))
