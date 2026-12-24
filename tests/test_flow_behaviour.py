# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic API server.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The Flow as a person hears it, on a library shaped like the owner's.

Four complaints, each pinned on a library that is mostly hard dance with a
calm corner (lo-fi, ambient, a little jazz), the descriptors drawn from what
``deezer/analysis.py`` measured on the arranged records of
``webapp/test/songs.mjs`` rendered and mastered (the numbers next to
``PROFILES``), some titles never analysed and the provider's catalogue titles
of the techno artists' close artists:

1. « je mets un truc en calme, je me retrouve avec de la techno »: a Calme or
   Très calme Flow plays nothing percussive or loud, analysed or not
   (``CalmTestCase``);
2. titles repeat: no title twice within a session of 100 picks, the client
   sending only its last 40 heard and skipping a third of them, a catalogue
   title included (``RepeatTestCase``);
3. a title skipped at its start weighs a little less for this person, one
   heard to its end a little more, both capped (``FeedbackTestCase``);
4. left alone for 100 titles the Flow stays near the style it started in
   while still playing new titles (``DriftTestCase``).

``NS_FLOW_BENCH=1`` prints the measures.
"""

import datetime
import json
import os
import random
import unittest

from neezer import db as dbmod
from neezer import discover, energy, genretree, listening
from neezer.db import (
    Album, Artist, ArtistLink, ArtistTop, ListenEvent, Track, TrackAnalysis,
    TrackNeighbor, User,
)

from .test_detach_a import _AppCase

BENCH = bool(os.environ.get("NS_FLOW_BENCH"))

#: Measured on the rendered records (tools/tempo_eval.py --render, then
#: ``_spectral`` + ``_measure_tempo``; the dance ones also limited to a club
#: master): ambient-pads no beat, LUFS -33, entropy 0.035; boombap low-passed
#: into a lo-fi 90 BPM, pulse 0.12-0.14, -26 to -12 LUFS, centroid 550 Hz,
#: entropy 0.07-0.25; mastered house 124 BPM, pulse 0.32, -8.6 LUFS, entropy
#: 0.56; techno 132, pulse 0.36-0.62, -8.4, centroid 3 340 Hz, entropy 0.58;
#: hardstyle 150 -6.5 / 0.51; gabber 185 -6.7 / 0.86; frenchcore 200 -6.1 /
#: 0.70. Each title draws inside its genre's ranges.
PROFILES = {
    #             bpm          conf    pulse        lufs          lra         centroid      entropy       flatness     fluxPeak
    "Ambient": ((None, None), (0, 0), (0.0, 0.05), (-30, -18), (5, 12), (900, 2500), (0.03, 0.12), (0.05, 0.15), (1.2, 2.2)),
    "Lo-fi": ((70, 90), (0.8, 1.0), (0.10, 0.30), (-16, -11), (3, 7), (500, 1200), (0.07, 0.28), (0.01, 0.05), (3.0, 5.5)),
    "Jazz / acoustique": ((80, 150), (0.4, 0.8), (0.10, 0.30), (-19, -13), (6, 12), (800, 1600), (0.10, 0.28), (0.01, 0.06), (3.0, 5.0)),
    "House": ((120, 126), (0.85, 1.0), (0.32, 0.55), (-9.5, -7), (2, 6), (1800, 2600), (0.45, 0.60), (0.12, 0.20), (3.5, 4.5)),
    "Techno": ((128, 140), (0.9, 1.0), (0.35, 0.65), (-9, -6.5), (3, 9), (2500, 3500), (0.50, 0.66), (0.20, 0.30), (3.0, 6.0)),
    "Hard techno": ((145, 160), (0.9, 1.0), (0.40, 0.70), (-8, -6), (2, 6), (2600, 3600), (0.55, 0.72), (0.22, 0.30), (3.5, 6.0)),
    "Hardcore": ((180, 200), (0.85, 1.0), (0.50, 0.80), (-7, -5), (2, 8), (1600, 3600), (0.65, 0.86), (0.06, 0.29), (4.0, 8.0)),
}
#: genre: (artists, titles each). Mostly hard dance, like the owner's library.
LAYOUT = {
    "Ambient": (4, 5), "Lo-fi": (6, 5), "Jazz / acoustique": (3, 4),
    "House": (6, 6), "Techno": (12, 6), "Hard techno": (6, 6), "Hardcore": (8, 6),
}
CALM = ("Ambient", "Lo-fi", "Jazz / acoustique")
#: Neighbouring genres a sound neighbour may cross to.
BRIDGES = (("Techno", "House"), ("Techno", "Hard techno"), ("Hard techno", "Hardcore"),
           ("House", "Lo-fi"), ("Lo-fi", "Ambient"), ("Lo-fi", "Jazz / acoustique"))


def features(genre, rng):
    bpm, conf, pulse, lufs, lra, cen, ent, flat, flux = PROFILES[genre]

    def u(r, nd=3):
        return round(rng.uniform(*r), nd) if r[0] is not None else None

    data = {"lufs": u(lufs, 1), "lra": u(lra, 1), "centroid": u(cen, 0), "entropy": u(ent),
            "flatness": u(flat), "fluxPeak": u(flux), "pulse": u(pulse), "rolloff": u(cen, 0) * 2.2}
    return u(bpm, 1), u(conf), data


def heavy(row):
    """What nobody calls calm, read from the stored measures alone (not from
    energy.py): a trusted beat at dance tempo with the bass on the grid, or a
    club-loud master, or a dense, noisy spectrum."""
    d = json.loads(row.data or "{}")
    beat = row.bpm and (row.bpm_confidence or 0) >= 0.3
    return bool(
        (beat and row.bpm >= 115 and (d.get("pulse") or 0) >= 0.3)
        or (d.get("lufs") is not None and d["lufs"] > -10)
        or (d.get("entropy") or 0) > 0.4
    )


class _HardLibrary(_AppCase):
    def setUp(self):
        super().setUp()
        from neezer.deezer import library

        self.root = library.get_root_folder(self.archive)
        self.user = User.get(User.name == "alice")
        rng = random.Random(5)
        self.by_genre = {g: [] for g in LAYOUT}
        self.genre_of = {}
        n = 0
        dz = 7000
        self.artists = {}
        for genre, (artists, per) in LAYOUT.items():
            for a in range(artists):
                dz += 1
                artist = Artist.create(name=f"{genre[:5]} {a}", deezer_id=str(dz))
                self.artists.setdefault(genre, []).append(artist)
                album = Album.create(name=f"{genre[:5]} {a} LP", artist=artist)
                for i in range(per):
                    n += 1
                    t = Track.create(
                        disc=1, number=i + 1, title=f"{genre[:5]} {a}-{i}", duration=200,
                        has_art=False, album=album, artist=artist, bitrate=0,
                        path=os.path.join(self.archive, f"{n}.flac"),
                        last_modification=1, root_folder=self.root, folder=self.root,
                    )
                    bpm, conf, data = features(genre, rng)
                    TrackAnalysis.create(track=t, style=genre, version=5, bpm=bpm,
                                         bpm_confidence=conf or 0, data=json.dumps(data))
                    self.by_genre[genre].append(t)
                    self.genre_of[t.id] = genre
        # Never analysed: techno and hardcore titles the analysis has not
        # reached yet (no row), and rows whose measure failed (no data).
        self.unanalysed = set()
        for genre, k in (("Techno", 6), ("Hardcore", 4)):
            for i in range(k):
                n += 1
                artist = self.artists[genre][i % len(self.artists[genre])]
                album = Album.get(Album.artist == artist)
                t = Track.create(
                    disc=1, number=50 + i, title=f"Fresh {genre} {i}", duration=200,
                    has_art=False, album=album, artist=artist, bitrate=0,
                    path=os.path.join(self.archive, f"{n}.flac"),
                    last_modification=1, root_folder=self.root, folder=self.root,
                )
                if i % 2:
                    TrackAnalysis.create(track=t, style=None, version=5)
                self.unanalysed.add(t.id)
                self.genre_of[t.id] = genre
        # Sound neighbours: inside a genre, and across the bridges.
        rows = []
        everything = [t for g in LAYOUT for t in self.by_genre[g]]
        for t in everything:
            g = self.genre_of[t.id]
            same = [o for o in self.by_genre[g] if o.id != t.id]
            near = rng.sample(same, min(8, len(same)))
            nbs = [(o, 0.8 + 0.15 * rng.random()) for o in near]
            for a, b in BRIDGES:
                other = b if g == a else a if g == b else None
                if other:
                    nbs += [(o, 0.82 + 0.1 * rng.random()) for o in rng.sample(self.by_genre[other], 3)]
            for rank, (o, s) in enumerate(sorted(nbs, key=lambda p: -p[1])):
                rows.append({"track": t.id, "neighbor": o.id, "score": s, "rank": rank})
        for i in range(0, len(rows), 200):
            TrackNeighbor.insert_many(rows[i : i + 200]).execute()
        # The provider's close artists of the techno ones: catalogue titles,
        # never analysed here.
        self.catalogue = set()
        for i, artist in enumerate(self.artists["Techno"][:4]):
            ref = str(9000 + i)
            ArtistLink.create(provider="deezer", artist_ref=artist.deezer_id, other_ref=ref,
                              other_name=f"Remote {i}", score=0.9, pos=i, fans=50000)
            for k in range(4):
                tref = str(90000 + 10 * i + k)
                ArtistTop.create(provider="deezer", ref=tref, artist_ref=ref, artist_name=f"Remote {i}",
                                 title=f"Remote {i} hit {k}", pos=k, duration=200)
                self.catalogue.add(f"deezer:{tref}")
        # The person: mostly techno and hardcore, some lo-fi, a little jazz,
        # heard two days ago (the Flow spares what was heard in the last 12 h).
        events = []
        at = dbmod.now() - datetime.timedelta(days=2)
        for genre, k, times in (("Techno", 14, 4), ("Hardcore", 8, 3), ("Lo-fi", 6, 3),
                                ("House", 4, 2), ("Jazz / acoustique", 3, 2), ("Ambient", 3, 2)):
            for t in self.by_genre[genre][:k]:
                for j in range(times):
                    events.append({"user": self.user.id, "track": t.id, "listened": 200,
                                   "outcome": 1, "at": at - datetime.timedelta(hours=j)})
        ListenEvent.insert_many(events).execute()
        self.rows = {r.track_id: r for r in TrackAnalysis.select()}
        energy.invalidate()
        discover.invalidate()
        discover.forget_sessions()

    def session(self, steps, energy_aim=None, styles=(), start=None, skip_every=0, seed=1,
                level=discover.DEFAULT_LEVEL, record=True):
        """Play a Flow like the player: one title at a time, ``heard`` capped
        at 40, the queue's tail as ``recent``, every few titles a skip, each
        change reported to /api/listen (``listening.record``); the pool and
        the profile are rebuilt as the minutes pass."""
        rng = random.Random(seed)
        heard = [] if start is None else [(start.id, 1)]
        played = [] if start is None else [start.id]
        keys = []
        sid = f"bench{seed}"
        for step in range(steps):
            s = discover.Session(heard=heard[-40:], energy=energy_aim)
            got = discover.flow_next(self.user, level, s, n=1, sid=sid, rng=rng,
                                     recent=played[-6:], exclude=set(played[-2:]), styles=styles)
            if not got:
                break
            c = got[0]
            keys.append(c.key)
            if c.track is not None:
                played.append(c.track)
                skipped = skip_every and step % skip_every == 0
                heard.append((c.track, -1 if skipped else 1))
                if record:
                    listening.record(self.user, Track[c.track], 5 if skipped else 200)
            if step % 3 == 2:  # four minutes a title: the profile's 120 s are long gone
                discover.invalidate(self.user)
            if step % 4 == 3:  # and the pool's 15 minutes
                discover.forget_sessions(self.user)
        return keys


class CalmTestCase(_HardLibrary):
    def picks(self, aim, runs=6, steps=12):
        out = []
        for seed in range(runs):
            out += self.session(steps, energy_aim=aim, seed=seed, record=False)
        return out

    def report(self, name, keys):
        loud = [k for k in keys if k in self.rows and heavy(self.rows[k])]
        unknown = [k for k in keys if k in self.unanalysed or k in self.catalogue
                   or (k in self.rows and not self.rows[k].data)]
        hard = [k for k in keys if self.genre_of.get(k) in ("Techno", "Hard techno", "Hardcore", "House")]
        if BENCH:
            print(f"\n{name}: {len(keys)} picks, heavy {len(loud)}, unmeasured {len(unknown)}, "
                  f"dance genres {len(hard)}")
        return loud, unknown, hard

    def test_calm_is_calm(self):
        keys = self.picks(0.3)
        loud, unknown, hard = self.report("Calme", keys)
        # measured: before, of 72 picks 66 heavy (house, techno: the calm 30 %
        # of a hard library by rank); after 0, every pick lo-fi, ambient or jazz.
        self.assertGreaterEqual(len(keys), 60)
        self.assertEqual(loud, [])
        self.assertEqual(unknown, [])
        self.assertEqual(hard, [])

    def test_very_calm_is_very_calm(self):
        keys = self.picks(0.1)
        loud, unknown, hard = self.report("Très calme", keys)
        self.assertGreaterEqual(len(keys), 40)
        self.assertEqual(loud, [])
        self.assertEqual(unknown, [])
        for k in keys:
            row = self.rows[k]
            d = json.loads(row.data)
            # no drums worth the name: no trusted beat above 95 BPM, quiet
            beat = row.bpm and row.bpm_confidence >= 0.3
            self.assertFalse(beat and row.bpm > 95, (self.genre_of[k], row.bpm))
            self.assertLessEqual(d["lufs"], -13, self.genre_of[k])

    def test_an_unmeasured_title_never_slips_into_a_calm_flow(self):
        # Most of the calm corner not analysed yet: only three lo-fi titles
        # carry their measures, the rest have no row or a row with no data.
        calm = [t for g in CALM for t in self.by_genre[g]]
        kept = {t.id for t in self.by_genre["Lo-fi"][-3:]}
        for t in calm:
            if t.id in kept:
                continue
            if len(t.title) % 2:
                TrackAnalysis.delete().where(TrackAnalysis.track == t.id).execute()
            else:
                TrackAnalysis.update(data=None, bpm=None).where(TrackAnalysis.track == t.id).execute()
        energy.invalidate()
        keys = self.picks(0.3, runs=4, steps=6)
        # measured: before, 24 picks: 23 house/techno/hardcore, 1 unmeasured,
        # never one of the three lo-fi; after, the three lo-fi titles in each
        # session of 6, then nothing (12 picks): a calm notch says it has
        # nothing calm left rather than play techno
        self.assertTrue(keys)
        self.assertLessEqual(set(keys), kept)

    def test_intense_stays_intense(self):
        keys = self.picks(0.9, runs=3)
        calm = [k for k in keys if self.genre_of.get(k) in CALM]
        self.assertGreaterEqual(len(keys), 30)
        self.assertEqual(calm, [])


class RepeatTestCase(_HardLibrary):
    def test_no_title_twice_in_a_session(self):
        start = self.by_genre["Techno"][20]
        worst = 0
        for seed in range(3):
            keys = self.session(100, start=start, skip_every=3, seed=seed)
            self.assertGreaterEqual(len(keys), 100)
            repeats = len(keys) - len(set(keys))
            worst = max(worst, repeats)
            if BENCH:
                print(f"\nrepeats seed {seed}: {repeats} of {len(keys)}")
        # measured: before 2-17 titles came back within 100 (skipped ones and
        # catalogue titles: neither is in the log the 12 h rule reads); after 0
        self.assertEqual(worst, 0)

    def test_a_catalogue_title_heard_is_not_the_next(self):
        # The player reports a catalogue title by its Deezer id, which the
        # library has no row for: it used to be dropped from "heard".
        refs = sorted(self.catalogue)
        heard = [{"id": r.split(":")[1], "s": 200} for r in refs[:-1]]
        for i in range(30):
            discover.forget_memory()
            r = self.client.post("/api/flow/next", json={"sid": f"c{i}", "d": 0.6, "heard": heard, "n": 2})
            self.assertEqual(r.status_code, 200, r.data)
            for t in r.json["tracks"]:
                self.assertNotIn(f"deezer:{t.get('deezer_id')}", refs[:-1])


    def test_a_start_gets_the_reserve_it_asks_for(self):
        # The player asks 3 at a start (one plays, one follows, one in reserve);
        # it was given 2, so the first skip after it had nothing ready.
        for asked, given in ((3, 3), (9, 3), (1, 1)):
            discover.forget_memory()
            r = self.client.post("/api/flow/next", json={"sid": f"n{asked}", "d": 0.3, "n": asked})
            ids = [t["id"] for t in r.json["tracks"]]
            self.assertEqual((len(ids), len(set(ids))), (given, given))


class FeedbackTestCase(_HardLibrary):
    def mult(self, track):
        discover.invalidate(self.user)
        return discover.feedback(self.user).get(track.id, 1.0)

    def test_an_early_skip_lowers_a_full_listen_raises_both_capped(self):
        a, b = self.by_genre["Lo-fi"][20], self.by_genre["Lo-fi"][21]
        self.assertEqual(self.mult(a), 1.0)
        listening.record(self.user, a, 4)   # skipped at the start
        listening.record(self.user, b, 200)  # heard to its end
        low, high = self.mult(a), self.mult(b)
        self.assertLess(low, 1.0)
        self.assertGreater(high, 1.0)
        # slightly: one event moves a title by about a tenth
        self.assertGreater(low, 0.85)
        self.assertLess(high, 1.15)
        for _ in range(60):
            listening.record(self.user, a, 3)
            listening.record(self.user, b, 200)
        floor, ceiling = self.mult(a), self.mult(b)
        self.assertLess(floor, low)
        self.assertGreater(ceiling, high)
        self.assertGreaterEqual(floor, discover.FEEDBACK_MIN)
        self.assertLessEqual(ceiling, discover.FEEDBACK_MAX)
        # a skip half way says less than one at the start
        c = self.by_genre["Lo-fi"][22]
        listening.record(self.user, c, 70)
        self.assertGreater(self.mult(c), low)

    def test_it_orients_the_flow(self):
        # Two groups started as often: one always heard to its end, the other
        # always left at a third (not a skip, not a listen).
        ended = self.by_genre["Lo-fi"][7:13]
        left = self.by_genre["Lo-fi"][13:19]
        for _ in range(3):
            for t in ended:
                listening.record(self.user, t, 200)
            for t in left:
                listening.record(self.user, t, 60)
        ListenEvent.update(at=dbmod.now() - datetime.timedelta(days=1)).execute()
        discover.invalidate(self.user)
        hits = {t.id: 0 for t in ended + left}
        for seed in range(60):
            discover.forget_memory()
            for k in self.session(4, energy_aim=0.3, seed=seed, record=False):
                if k in hits:
                    hits[k] += 1
        good = sum(hits[t.id] for t in ended)
        less = sum(hits[t.id] for t in left)
        if BENCH:
            print(f"\nfeedback: heard to the end {good}, left past the middle {less}")
        # measured (30 calm sessions of 4): before 0 against 7 (nothing told
        # them apart, the draw did); after 16 against 10: more, not only
        self.assertGreater(good, 1.3 * less)
        # « more, not only »: a title left past a third is a mild negative
        # (x0.89 here), far from the floor, so it stays in the draw. Asserted on
        # the multiplier: the draws it wins (1 to 4 in 240, measured over nine
        # hash seeds) are too few to assert on without a flaky zero.
        for t in left:
            self.assertGreater(
                discover.feedback(self.user).get(t.id, 1.0), discover.FEEDBACK_MIN + 0.2
            )


class DriftTestCase(_HardLibrary):
    def test_left_alone_it_stays_near_its_start(self):
        start = self.by_genre["Techno"][30]
        for seed in range(2):
            # each run a day of its own: yesterday's session is not today's
            discover.forget_memory()
            ListenEvent.update(at=dbmod.now() - datetime.timedelta(days=2)).execute()
            discover.invalidate(self.user)
            keys = self.session(100, start=start, seed=seed)
            tracks = [k for k in keys if k in self.genre_of]
            dist = [genretree.distance(self.genre_of[k], "Techno") for k in tracks]
            far = sum(1 for d in dist if d > 0.45)
            if BENCH:
                share = {}
                for k in tracks:
                    share[self.genre_of[k]] = share.get(self.genre_of[k], 0) + 1
                print(f"\ndrift seed {seed}: mean {sum(dist) / len(dist):.2f}, far {far}, {share}")
            # measured: before, 1 to 62 of 100 in lo-fi, ambient or jazz
            # (distance 1 from techno) depending on the draw; after 0, the
            # mean distance 0.11-0.16 (house, hard techno, hardcore: 0.1-0.3)
            self.assertEqual(far, 0)
            self.assertLessEqual(sum(dist) / len(dist), 0.25)
            # still new titles: nothing twice
            self.assertEqual(len(keys), len(set(keys)))
            self.assertGreaterEqual(len(keys), 100)

    def turned(self, heard, runs, tag):
        """Calm titles in 30 picks after one "plus comme ça" on a lo-fi title,
        each run a draw of its own."""
        lofi = self.by_genre["Lo-fi"][25]
        out = []
        for r in range(runs):
            discover.forget_memory()
            s = discover.Session(heard=[(t.id, 1) for t in heard], more=[lofi.id])
            rng = random.Random(r)
            got = []
            for i in range(30):
                got += [c.key for c in discover.flow_next(self.user, 0.35, s, sid=f"{tag}{r}", rng=rng,
                                                          recent=got[-6:])]
                s.heard.append((got[-1], 1))
            out.append(sum(1 for k in got if self.genre_of.get(k) in CALM))
        return out

    def test_a_user_action_turns_it(self):
        # Anchored on its start, the Flow must still follow the person: one
        # "plus comme ça" on a lo-fi title during a techno session turns EVERY
        # session, whatever the draw.
        turned = self.turned([self.by_genre["Techno"][30]], 12, "turn")
        # measured over 24 libraries x 12 draws (the ids, hence the draw,
        # differ every run): 20-28 of 30 calm; before, 28 of 288 sessions
        # under 15 and 24 at 1-10 (1 calm title: the press ignored), when a
        # bridge title (house) came first and froze the energy aim
        self.assertGreaterEqual(min(turned), 15, turned)

    def test_the_press_holds_after_a_lively_title(self):
        # The draw right after the press offered house (a bridge of the lo-fi
        # title's neighbours): the session's start energy, the mean of its
        # first three titles heard through, is lively — the press still turns
        # it (discover._energy_aim: the pressed title's energy is the start).
        start = self.by_genre["Techno"][30]
        turned = self.turned([start] + self.by_genre["House"][20:22], 8, "bridge")
        # measured over 6 libraries x 8 draws: 22-28 of 30 calm; before, 0 in
        # every run (aim 0.75, lo-fi at 0.31 held at x0.005)
        self.assertGreaterEqual(min(turned), 15, turned)


if __name__ == "__main__":
    unittest.main()
