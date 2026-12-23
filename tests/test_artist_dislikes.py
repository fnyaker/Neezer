# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic API server.
#
# Distributed under terms of the GNU AGPLv3 license.

"""« Je n'aime pas cet artiste » (neezer/dislikes.py, ``artist_mute``): its
titles leave everything the app picks by itself, under whatever id it is named,
and nothing the person opens themselves."""

import datetime
import json
import os
import random
import unittest
import unittest.mock

from neezer import discover, dislikes, listening, moods, radio
from neezer.db import (
    Album, Artist, ArtistLink, ArtistMute, ArtistRelease, EntityRef, Playlist, StarredArtist,
    Track, TrackAnalysis, TrackArtist, User, now,
)

from .test_discover import _Library, count_statements
from .test_radio_mix import _Graph


class _Artists(_Library):
    def artist(self, name):
        return Artist.get(Artist.name == name)

    def ids_of(self, name):
        return {str(t.id) for t in self.tracks[name]}

    def mute(self, on=True, **body):
        r = self.client.open("/api/discover/mute", method="POST" if on else "DELETE", json=body)
        self.assertEqual(r.status_code, 200, r.data)
        return r.json

    def artists_of(self, tracks):
        return {t["artist"]["name"] for t in tracks}

    def listed(self):
        return [a["name"] for a in self.client.get("/api/me/dislikes").json["artists"]]


class PicksTestCase(_Artists):
    def flows(self):
        seen = set()
        for s in range(12):
            seen |= self.artists_of(self.client.get(f"/api/flow?d=0.4&seed={s}").json["tracks"])
        return seen

    def test_the_flow_leaves_the_artist_out_played_near_or_catalogue(self):
        before = self.flows()
        self.assertTrue({"Fav", "Other", "Near", "Stranger"} <= before, before)
        self.mute(provider="deezer", id="300")   # Other: near by sound
        self.mute(provider="deezer", id="200")   # Near: the provider's close artist
        self.mute(provider="deezer", id="700")   # Stranger: catalogue only
        after = self.flows()
        self.assertFalse({"Other", "Near", "Stranger"} & after, after)
        self.assertIn("Fav", after)

    def test_a_played_artist_leaves_the_taste_and_the_flow(self):
        self.mute(provider="deezer", id="100")
        taste = discover.profile(self.user)
        fav = self.artist("Fav")
        self.assertNotIn(fav.id, taste.artists)
        self.assertFalse({t.id for t in self.tracks["Fav"]} & set(taste.tracks))
        self.assertNotIn("Fav", self.flows())

    def test_the_flow_s_next_title_too_in_a_session_already_open(self):
        body = {"sid": "s1", "d": 0.4, "n": 3}
        self.client.post("/api/flow/next", json=body)
        self.mute(provider="deezer", id="300")
        for _ in range(12):
            r = self.client.post("/api/flow/next", json=body)
            self.assertNotIn("Other", self.artists_of(r.json["tracks"]))

    def test_the_home_rows_leave_it_out(self):
        for provider, i in (("deezer", "200"), ("deezer", "700"), ("local", str(self.artist("Other").id))):
            self.mute(provider=provider, id=i)
        for s in range(6):
            r = self.client.get(f"/api/recommend?d=0.4&seed={s}").json
            gone = {"Other", "Near", "Stranger"}
            self.assertFalse(gone & self.artists_of(r["tracks"]))
            self.assertFalse(gone & self.artists_of(r["albums"]))
            self.assertFalse(gone & {a["name"] for a in r["artists"]})

    def test_the_genre_station_leaves_it_out(self):
        def station():
            return self.artists_of(self.client.get("/api/radio/genre/Hardcore?d=0.4").json["tracks"])

        self.assertIn("Other", station())
        self.mute(provider="deezer", id="300")
        self.assertNotIn("Other", station())

    def test_the_mood_mixes_leave_it_out(self):
        for i, t in enumerate(t for ts in self.tracks.values() for t in ts):
            TrackAnalysis.update(
                bpm=120 + i % 5, bpm_confidence=0.99,
                data=json.dumps({"centroid": 1000 + i, "fluxPeak": 1.0}),
            ).where(TrackAnalysis.track == t).execute()
        other = {t.id for t in self.tracks["Other"]}
        ranks = {t.id: 0.9 for ts in self.tracks.values() for t in ts}
        with unittest.mock.patch.object(moods.energy, "ranks", lambda: ranks):
            moods.invalidate()
            items = {it.track for it in moods.catalog(self.user).get("energie").items}
            self.assertTrue(other <= items)
            self.mute(provider="deezer", id="300")
            items = {it.track for it in moods.catalog(self.user).get("energie").items}
        self.assertTrue(items)
        self.assertFalse(other & items)

    def test_the_new_releases_keep_only_what_is_followed(self):
        today = now().date().isoformat()
        for ref, name in (("100", "Fav"), ("300", "Other"), ("200", "Near")):
            ArtistRelease.create(provider="deezer", ref="r" + ref, artist_ref=ref, artist_name=name,
                                 title=name + " new", kind="album", released=today, found=now())
        for t in self.tracks["Other"]:
            listening.record(self.user, t, 200)

        def names():
            return {r["artist"]["name"] for r in self.client.get("/api/releases").json["releases"]}

        self.assertEqual(names(), {"Fav", "Other", "Near"})
        self.mute(provider="deezer", id="300")
        self.mute(provider="deezer", id="200")
        self.assertEqual(names(), {"Fav"})

    def test_a_split_record_keeps_only_the_followed_artist_s_titles(self):
        ArtistRelease.create(
            provider="deezer", ref="r1", artist_ref="100", artist_name="Fav", title="Split", kind="ep",
            released=now().date().isoformat(), found=now(),
            tracks=json.dumps([{"r": "11", "t": "Ours", "d": 200, "a": [["100", "Fav"]]},
                               {"r": "12", "t": "Theirs", "d": 200, "a": [["300", "Other"]]}]))

        def titles():
            return [t["title"] for t in self.client.get("/api/releases").json["tracks"]]

        self.assertEqual(titles(), ["Ours", "Theirs"])
        self.mute(provider="deezer", id="300")
        self.assertEqual(titles(), ["Ours"])

    def test_an_artist_page_s_neighbours_leave_it_out(self):
        def related():
            return {a["name"] for a in self.client.get(f"/api/artist/{self.artist('Fav').id}").json["related"]}

        self.assertIn("Other", related())
        self.mute(provider="deezer", id="300")
        self.assertNotIn("Other", related())

    def test_its_record_is_not_offered_for_a_guest_s_title_on_it(self):
        lp = Album.create(name="Other & friends", artist=self.artist("Other"))
        guest = Artist.create(name="Guest")
        t = Track.create(
            disc=1, number=1, title="Guest spot", duration=200, has_art=False, album=lp, artist=guest,
            bitrate=0, path=os.path.join(self.archive, "guest.flac"), last_modification=1,
            root_folder=self.root, folder=self.root)
        TrackAnalysis.create(track=t, style="Hardcore", version=5)
        pool = {t.id: discover.Cand(t.id, 0.4, 0.9, "", track=t.id, artist=guest.id)}

        def offered():
            discover.invalidate()
            got = discover.album_candidates(
                self.user, discover.profile(self.user), 0.4, random.Random(1), pool=dict(pool))
            return ("local", lp.id) in {ref for _s, ref, _w, _d in got}

        self.assertTrue(offered())
        self.mute(provider="deezer", id="300")
        self.assertFalse(offered())

    def test_the_explorer_s_answer_leaves_it_out_for_that_person_only(self):
        from neezer.db import Discovery
        from neezer.webui import explorer as W

        def found(i, ref, name):
            return {"deezer_id": str(i), "title": f"T{i}", "artist": name, "artist_ref": ref,
                    "album": "A", "album_ref": "5", "cover": None, "duration": 200,
                    "style": "Hardcore", "confidence": 0.9}

        W._cache_write("Hardcore", 3, W._payload("Hardcore", 3, [{
            "id": "42", "title": "P", "cover": None, "nb_tracks": 30, "matched": 2,
            "tracks": [found(1, "300", "Other"), found(2, "900", "Else")]}]))
        for i, ref, name in ((3, "300", "Other"), (4, "900", "Else")):
            Discovery.create(deezer_id=str(i), state="new", target="Hardcore", style="Hardcore",
                             confidence=0.9, found=now(), payload=json.dumps(found(i, ref, name)))
        TrackAnalysis.update(style_confidence=0.9).execute()

        def asked():
            # Deezer's sweep, whatever a thread of another test just learnt of it.
            with unittest.mock.patch.object(W, "_lists_source", lambda: None):
                body = self.client.get("/api/explorer/discover?style=Hardcore&level=3").json
            rows = [t for p in body["playlists"] for t in p["tracks"]]
            return {t["deezer_id"] for t in rows}, self.artists_of(rows), body["playlists"][0]["matched"]

        ids, names, matched = asked()
        self.assertTrue({"1", "2", "3", "4"} <= ids)
        self.assertIn("Other", names)  # found, heard before, and its own archived titles
        self.assertEqual(matched, 2)
        self.mute(provider="deezer", id="300")
        ids, names, matched = asked()
        self.assertTrue({"2", "4"} <= ids)
        self.assertNotIn("Other", names)
        self.assertEqual(matched, 1)

    def test_what_the_person_opens_is_untouched(self):
        other = self.artist("Other")
        self.mute(provider="deezer", id="300")
        page = self.client.get("/api/artist/300").json
        self.assertTrue(page["artist"]["is_disliked"])
        self.assertTrue(page["top"])
        self.assertEqual(len(self.client.get("/api/artist/300/tracks").json["tracks"]), 6)
        self.assertEqual(self.artists_of(self.client.get(f"/api/album/{other.albums[0].id}").json["tracks"]),
                         {"Other"})

    def test_an_artist_only_featured_does_not_take_the_title_out(self):
        t = self.tracks["Fav"][4]
        TrackArtist.create(track=t, artist=self.artist("Other"), role="Featured", position=1)
        self.mute(provider="deezer", id="300")
        self.assertFalse(dislikes.load(self.user).out(t.id))


class RadioTestCase(_Graph):
    def setUp(self):
        super().setUp()
        self.bad = self.rows["X"][5].artist
        self.theirs = {t.id for t in self.rows["X"] if t.artist_id == self.bad.id}

    def draws(self):
        out = set()
        for s in range(20):
            out |= set(radio.build(self.user, [self.seed.id], 12, rng=random.Random(s)))
        return out

    def test_the_radio_and_the_playlist_s_suggestions_leave_it_out(self):
        self.assertTrue(self.theirs & self.draws())
        pl = Playlist.create(user=self.user, name="p")
        for t in self.rows["X"][:3]:
            pl.add(t)
        pl.save()

        def suggested():
            r = self.client.get(f"/api/playlist/{pl.id}/recommendations?limit=20").json["tracks"]
            return {t["artist"]["name"] for t in r}

        self.assertIn(self.bad.name, suggested())
        dislikes.set_artist_disliked(self.user, True, artist=self.bad)
        self.assertFalse(self.theirs & self.draws())
        got = suggested()
        self.assertTrue(got)
        self.assertNotIn(self.bad.name, got)

    def test_a_radio_started_on_the_artist_still_plays_it(self):
        dislikes.set_artist_disliked(self.user, True, artist=self.bad)
        r = self.client.get(f"/api/radio/artist/{self.bad.id}").json["tracks"]
        self.assertGreaterEqual(sum(t["artist"]["name"] == self.bad.name for t in r), 3)
        nxt = self.client.post("/api/radio/next", json={
            "seed": {"kind": "artist", "id": str(self.bad.id)}, "n": 20}).json["tracks"]
        self.assertIn(self.bad.name, {t["artist"]["name"] for t in nxt})

    def test_a_radio_started_on_one_of_its_titles_keeps_that_title_only(self):
        dislikes.set_artist_disliked(self.user, True, artist=self.bad)
        t = self.rows["X"][5]
        r = self.client.get(f"/api/radio/track/{t.id}").json["tracks"]
        self.assertGreaterEqual(len(r), 20)
        self.assertNotIn(self.bad.name, {x["artist"]["name"] for x in r})


class IdentityTestCase(_Artists):
    def test_a_deezer_id_and_the_row_s_uuid_are_one_artist(self):
        other = self.artist("Other")
        got = self.mute(provider="local", id=str(other.id))
        self.assertEqual(set(got["keys"]), {str(other.id), "300"})
        self.assertTrue(got["ok"] and got["disliked"])
        self.mute(provider="deezer", id="300")  # the same one again
        self.assertEqual(ArtistMute.select().count(), 1)
        self.assertEqual(self.listed(), ["Other"])
        self.assertEqual(set(self.client.get("/api/me/favorite-ids").json["disliked_artists"]),
                         {str(other.id), "300"})
        self.mute(on=False, provider="local", id=str(other.id))
        self.assertEqual(ArtistMute.select().count(), 0)
        self.assertFalse(dislikes.load(self.user))

    def test_a_mute_an_older_app_stored_under_the_uuid_filters_and_comes_off(self):
        """Before, an artist muted while it had no Deezer id kept its UUID for
        ever, and one muted from the catalogue never reached its local row."""
        near, other = self.artist("Near"), self.artist("Other")
        ArtistMute.create(user=self.user, provider="local", ref=str(near.id))
        ArtistMute.create(user=self.user, provider="deezer", ref="300")
        discover.invalidate(self.user)
        dislikes.invalidate(self.user)
        d = dislikes.load(self.user)
        self.assertEqual(d.artists, {near.id, other.id})
        self.assertTrue(d.artist_out("200") and d.artist_out("300"))
        self.assertEqual(set(self.listed()), {"Near", "Other"})
        self.mute(on=False, provider="deezer", id="200")
        self.mute(on=False, provider="local", id=str(other.id))
        self.assertEqual(ArtistMute.select().count(), 0)

    def test_the_person_s_own_files_of_that_artist_are_it_too(self):
        mine = Artist.create(name="other")  # no Deezer id, the same name
        album = Album.create(name="Rip", artist=mine)
        t = Track.create(disc=1, number=1, title="Rip", duration=1, has_art=False, album=album,
                         artist=mine, bitrate=0, path=os.path.join(self.archive, "rip.flac"),
                         last_modification=1, root_folder=self.root, folder=self.root)
        homonym = Artist.create(name="Other", deezer_id="301")
        self.mute(provider="deezer", id="300")
        self.assertTrue(dislikes.load(self.user).out(t.id))
        self.assertNotIn(homonym.id, dislikes.load(self.user).artists)  # another Deezer id
        self.assertEqual(self.listed(), ["Other"])
        self.mute(on=False, provider="local", id=str(mine.id))
        self.assertEqual(self.listed(), [])
        # and a catalogue title named like an artist known only by its files
        lone = Artist.create(name="Stranger")
        Track.update(artist=lone).where(Track.id == t.id).execute()
        self.mute(provider="local", id=str(lone.id))
        self.assertTrue(dislikes.load(self.user).artist_out("700", "Stranger"))

    def test_an_id_mapped_by_entity_ref_reaches_its_row(self):
        far = self.artist("Far")
        EntityRef.create(kind="artist", provider="deezer", ref="555", entity=far.id)
        self.mute(provider="deezer", id="555")
        self.assertIn(far.id, dislikes.load(self.user).artists)
        self.mute(on=False, provider="deezer", id="500")
        self.assertEqual(ArtistMute.select().count(), 0)


class RouteTestCase(_Artists):
    def test_following_and_disliking_exclude_each_other_and_undo_gives_back(self):
        self.assertTrue(self.mute(provider="deezer", id="100")["unfollowed"])
        self.assertEqual(StarredArtist.select().count(), 0)
        self.mute(on=False, provider="deezer", id="100", follow=True)
        self.assertEqual(StarredArtist.select().count(), 1)
        self.assertEqual(self.listed(), [])
        # an artist that was not followed is not followed by a removal
        self.assertNotIn("unfollowed", self.mute(provider="deezer", id="300"))
        r = self.client.post("/api/favorite/artist", json={"id": "300", "on": True})
        self.assertEqual(r.status_code, 200, r.data)
        self.assertEqual(set(r.json["undisliked"]), {"300", str(self.artist("Other").id)})
        self.assertEqual(self.listed(), [])

    def test_a_subsonic_star_takes_it_back(self):
        other = self.artist("Other")
        self.mute(provider="deezer", id="300")
        r = self.client.get("/rest/star.view", query_string={
            "u": "alice", "p": self.PASSWORD if hasattr(self, "PASSWORD") else "Alic3",
            "c": "t", "v": "1.16.0", "artistId": str(other.id)})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(StarredArtist.select().where(StarredArtist.starred == other).count(), 1, r.data)
        self.assertEqual(self.listed(), [])

    def test_the_list_newest_first_with_names_in_a_bounded_number_of_statements(self):
        self.mute(provider="deezer", id="300")
        ArtistMute.update(created=now() - datetime.timedelta(days=1)).execute()
        self.mute(provider="deezer", id="700")                  # known from the close artists
        self.mute(provider="deezer", id="900", name="Nommé")    # known from the client only
        rows = self.client.get("/api/me/dislikes").json["artists"]
        self.assertEqual({a["name"] for a in rows[:2]}, {"Stranger", "Nommé"})
        self.assertEqual((rows[2]["name"], rows[2]["deezer_id"]), ("Other", "300"))
        self.assertEqual(rows[2]["picture"], f"/api/cover/{rows[2]['id']}")
        for i in range(60):
            ref = str(5000 + i)
            Artist.create(name=f"A{i}", deezer_id=ref)
            ArtistMute.create(user=self.user, provider="deezer", ref=ref)
        self.assertLessEqual(count_statements(lambda: dislikes.artists(self.user)), 7)
        self.assertLessEqual(count_statements(lambda: dislikes.load(self.user, fresh=True)), 6)
        self.assertEqual(len(self.listed()), 63)

    def test_an_artist_kept_only_for_its_name_is_no_library_artist(self):
        self.mute(provider="deezer", id="900", name="Nommé")
        Artist.prune()
        self.assertEqual(self.listed(), ["Nommé"])
        self.assertEqual(Artist.select().where(~Artist.only_disliked()).count(), 6)
        self.mute(on=False, provider="deezer", id="900")
        Artist.prune()
        self.assertIsNone(Artist.get_or_none(Artist.name == "Nommé"))

    def test_an_older_app_s_body_still_answers_ok(self):
        self.assertTrue(self.mute(provider="deezer", id="999")["ok"])
        self.assertTrue(self.mute(id="998")["ok"])  # the provider defaults to deezer
        self.assertEqual(self.listed(), ["Artiste inconnu"] * 2)

    def test_bad_input_and_strangers(self):
        for bad in ({}, {"id": "../x"}, {"id": "²"}, {"id": "1" * 40}, {"provider": "local", "id": "5"},
                    {"provider": "spotify", "id": "1"}):
            for method in ("POST", "DELETE"):
                r = self.client.open("/api/discover/mute", method=method, json=bad)
                self.assertEqual(r.status_code, 400, bad)
        r = self.client.post("/api/discover/mute", json={
            "provider": "local", "id": "12345678-1234-1234-1234-123456789abc"})
        self.assertEqual(r.status_code, 404)
        self.assertIn(self.app.test_client().post("/api/discover/mute", json={"id": "300"}).status_code,
                      (401, 403))
        from neezer.managers.user import UserManager

        UserManager.add("bob", "B0bpass", admin=False)
        self.mute(provider="deezer", id="300")
        self.assertFalse(dislikes.load(User.get(User.name == "bob")))

    def test_the_third_title_s_offer_knows_the_artist_by_any_id(self):
        ArtistMute.create(user=self.user, provider="local", ref=str(self.artist("Other").id))
        dislikes.invalidate(self.user)
        for t in self.tracks["Other"][:4]:
            r = self.client.post("/api/dislike", json={"id": str(t.id), "on": True}).json
            self.assertNotIn("artist_hint", r)


if __name__ == "__main__":
    unittest.main()
