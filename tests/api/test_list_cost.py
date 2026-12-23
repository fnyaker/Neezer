# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The Subsonic lists cost a fixed number of statements, and say the same thing.

They read their relations, stars, covers and counts per row: 22 548 statements
and 7 s of CPU for the favourites of a real library (4 000 titles, 500 albums).
The list is grown here and the count must not move; what each entry says is
pinned on the shapes where a batched read could differ from a per-row one.
"""

import datetime
import json
import os
import tempfile
import unittest
from xml.etree import ElementTree

from peewee import MySQLDatabase, SqliteDatabase

from neezer.db import (
    Album,
    Artist,
    ClientPrefs,
    Folder,
    Playlist,
    PlaylistTrack,
    PodcastChannel,
    PodcastEpisode,
    RatingFolder,
    RatingTrack,
    StarredAlbum,
    StarredArtist,
    StarredFolder,
    StarredTrack,
    Track,
    TrackArtist,
    User,
    db,
)

from .apitestbase import ApiTestBase
from .test_playlist import count_statements

DAY = datetime.datetime(2025, 3, 1)


class ListCostTestCase(ApiTestBase):
    def setUp(self):
        super().setUp()
        self.alice = User.get(name="alice")
        self.bob = User.get(name="bob")
        self.root = Folder.create(root=True, name="Root", path="/r")
        self.count = 0

    def grow(self, count):
        """``count`` more artists, each with a folder, an album and two titles,
        all of them starred, rated and credited to two artists."""
        with db.atomic():
            for n in range(self.count, self.count + count):
                artist = Artist.create(name=f"Artist {n:03}", deezer_id=str(n))
                guest = Artist.create(name=f"Guest {n:03}")
                parent = Folder.create(
                    root=False, name=f"Artist {n:03}", path=f"/r/{n}", parent=self.root
                )
                folder = Folder.create(
                    root=False, name=f"Disc {n:03}", path=f"/r/{n}/d", parent=parent,
                    cover_art="cover.jpg" if n % 2 else None,
                )
                album = Album.create(name=f"Disc {n:03}", artist=artist)
                for k in range(2):
                    track = self.track(f"Song {n:03} {k}", album, folder, number=k)
                    TrackArtist.create(track=track, artist=artist, role="Main", position=0)
                    TrackArtist.create(track=track, artist=guest, role="Featured", position=1)
                    StarredTrack.create(user=self.alice, starred=track, date=DAY)
                    RatingTrack.create(user=self.bob, rated=track, rating=3)
                StarredArtist.create(user=self.alice, starred=artist, date=DAY)
                StarredAlbum.create(user=self.alice, starred=album, date=DAY)
                StarredFolder.create(user=self.alice, starred=folder, date=DAY)
                RatingFolder.create(user=self.alice, rated=folder, rating=4)
                show = PodcastChannel.create(user=self.alice, title=f"Show {n}", url="")
                PodcastEpisode.create(channel=show, title="E", publish_date=DAY)
                PlaylistTrack.create(
                    playlist=Playlist.create(user=self.alice, name=f"Mix {n}"), track=track, index=0
                )
        self.count += count

    def track(self, title, album, folder, **fields):
        self.serial = getattr(self, "serial", 0) + 1
        values = dict(
            title=title, album=album, artist=album.artist, folder=folder,
            root_folder=self.root, path=f"{folder.path}/{self.serial}.mp3", disc=1,
            number=1, duration=10, bitrate=320, last_modification=1, genre="Pop",
            year=2001, created=DAY,
        )
        values.update(fields)
        return Track.create(**values)

    def ask(self, endpoint, user="alice", **args):
        password = {"alice": "Alic3", "bob": "B0b"}[user]
        query = dict(u=user, p=password, v=self.apiVersion, c="tests", f="json", **args)
        with count_statements() as counts:
            rv = self.client.get(f"/rest/{endpoint}.view", query_string=query)
        body = json.loads(rv.data)["subsonic-response"]
        self.assertEqual(body["status"], "ok", body)
        return body, sum(counts.values())

    def test_the_statements_do_not_follow_the_length_of_the_list(self):
        artist = Artist.create(name="Prolific")
        library = Folder.create(root=False, name="All", path="/r/all", parent=self.root)

        def prolific(first, last):
            with db.atomic():
                for n in range(first, last):
                    self.track(
                        f"Long {n}", Album.create(name=f"Long {n}", artist=artist), library
                    )

        # The most each may cost, measured on SQLite with 60 entries, the
        # session's own statements included.
        budgets = {
            ("getStarred", ()): 20,
            ("getStarred2", ()): 22,
            ("getArtists", ()): 5,
            ("getIndexes", ()): 6,
            ("getAlbumList", (("type", "newest"), ("size", 500))): 8,
            ("getAlbumList2", (("type", "newest"), ("size", 500))): 7,
            ("getRandomSongs", (("size", 500),)): 11,
            ("getSongsByGenre", (("genre", "Pop"), ("count", 500))): 11,
            ("search", (("any", "Disc"), ("count", 60))): 12,
            ("search", (("title", "Song"), ("count", 60))): 12,
            ("search2", (("query", "Disc"), ("albumCount", 500))): 10,
            ("search2", (("query", "Song"), ("songCount", 500))): 13,
            ("search3", (("query", "Disc"), ("albumCount", 500))): 9,
            ("search3", (("query", "Artist"), ("artistCount", 500))): 7,
            ("getArtist", (("id", str(artist.id)),)): 12,
            ("getMusicDirectory", (("id", str(self.root.id)),)): 10,
            ("getMusicDirectory", (("id", str(library.id)),)): 14,
            ("getPodcasts", ()): 4,
            ("getPlaylists", ()): 5,
            ("getNewestPodcasts", (("count", 100),)): 4,
        }
        prolific(0, 10)
        self.grow(10)
        for endpoint, args in budgets:  # what only a first request reads
            self.ask(endpoint, **dict(args))
        small = {k: self.ask(k[0], **dict(k[1])) for k in budgets}
        prolific(10, 60)
        self.grow(50)
        for key, most in budgets.items():
            with self.subTest(endpoint=key[0], args=key[1][:1]):
                body, statements = self.ask(key[0], **dict(key[1]))
                before, first = small[key]
                self.assertGreater(len(json.dumps(body)), 2 * len(json.dumps(before)))
                self.assertLessEqual(statements, first)
                self.assertLessEqual(statements, most)

    def test_the_favourites_say_what_each_row_says_alone(self):
        self.grow(12)
        body, _n = self.ask("getStarred2")
        starred = body["starred2"]
        self.assertEqual(
            [len(starred[k]) for k in ("artist", "album", "song")], [12, 12, 24]
        )
        for rows, name in (("song", "title"), ("album", "name"), ("artist", "name")):
            starred[rows].sort(key=lambda row: row[name])
        for song in starred["song"]:
            alone, _n = self.ask("getSong", id=song["id"])
            self.assertEqual(song, alone["song"])
        for album in starred["album"]:
            alone, _n = self.ask("getAlbum", id=album["id"])
            del alone["album"]["song"]
            self.assertEqual(album, alone["album"])
        for artist in starred["artist"]:
            alone, _n = self.ask("getArtist", id=artist["id"])
            del alone["artist"]["album"]
            self.assertEqual(artist, alone["artist"])
        # A number on every engine: PostgreSQL's average is a numeric, which
        # went out as "3.0000000000000000".
        self.assertEqual(starred["song"][0]["averageRating"], 3)
        self.assertEqual(starred["song"][0]["displayArtist"], "Artist 000 feat. Guest 000")
        body, _n = self.ask("getStarred")
        first, second = sorted(body["starred"]["album"], key=lambda a: a["title"])[:2]
        self.assertEqual(first["artist"], "Artist 000")
        self.assertEqual((first["userRating"], first["averageRating"]), (4, 4))
        self.assertEqual(first["starred"], DAY.isoformat())
        self.assertNotIn("coverArt", first)
        self.assertEqual(second["coverArt"], second["id"])

    def test_a_title_read_as_a_tuple_is_the_title_read_alone(self):
        """Every list of ``Track.read_list`` against ``as_subsonic_child`` of the
        plain rows, byte for byte and in the same order, whatever the title."""
        made = tempfile.TemporaryDirectory()
        self.addCleanup(made.cleanup)
        self.root.path = made.name
        self.root.save()
        titles = []

        def add(name="a.mp3", cover=None, credits=(), **fields):
            n = len(titles)
            artist = Artist.create(name=f"Artiste {n}")
            folder = Folder.create(
                root=False, name=f"D{n}", path=f"{made.name}/é{n}", parent=self.root, cover_art=cover
            )
            fields = {"path": f"{folder.path}/{name}", "title": f"Titre {n}", "number": n, **fields}
            album = Album.create(name=f"Album {n}", artist=artist)
            titles.append(self.track(fields.pop("title"), album, folder, **fields))
            for position, (who, role) in enumerate(credits):
                TrackArtist.create(
                    track=titles[-1], artist=Artist.create(name=who), role=role, position=position
                )
            return titles[-1]

        for title in ("Titre \"é\" \\ </b>&", "Titre \u2028\x7f 😀", "Titre \t\n'"):
            add(title=title)
        for name in ("a", ".flac", "a.b.OPUS", "a.xyz", "é ü.M4A"):
            add(name)
        here = add("here.flac", cover="c.jpg")
        os.makedirs(os.path.dirname(here.path))
        with open(here.path, "wb") as f:
            f.write(b"x" * 1234)
        add(has_art=True, cover="c.jpg", deezer_id="1")
        add(deezer_id="2", year=0)
        add(deezer_id="", year=None, bitrate=0, duration=0)
        add(youtube_id="dQw4w9WgXcQ")
        add(path="/x")
        add(created=datetime.datetime(2025, 3, 1, 10, 20, 30, 1500))
        add(credits=[("X", "Main"), ("Y é", "Main"), ("Z", "Featured")])
        add(credits=[("Z", "Featured"), ("W", "Featured")])
        add(owner=self.alice)
        add(owner=self.bob)
        mix = Playlist.create(user=self.alice, name="Mix", public=True)
        for n, track in enumerate([*titles, titles[-4], titles[-3]]):  # two of them twice
            PlaylistTrack.create(playlist=mix, track=track, index=n)
        for n, track in enumerate(titles):
            for user in (self.alice, self.bob):
                if track.readable_by(user):
                    date = DAY.replace(microsecond=n % 2)
                    StarredTrack.create(user=user, starred=track, date=date)
            if n % 3:
                RatingTrack.create(user=self.alice, rated=track, rating=1 + n % 5)
            if n % 2:
                RatingTrack.create(user=self.bob, rated=track, rating=2)

        lists = {
            ("getPlaylist", "playlist", "entry"): {"id": str(mix.id)},
            ("getStarred", "starred", "song"): {},
            ("getStarred2", "starred2", "song"): {},
            ("getRandomSongs", "randomSongs", "song"): {"size": 500},
            ("getSongsByGenre", "songsByGenre", "song"): {"genre": "Pop", "count": 500},
            ("search2", "searchResult2", "song"): {"query": "Titre", "songCount": 500},
            ("search3", "searchResult3", "song"): {"query": "Titre", "songCount": 500},
        }
        for form in (None, "mp3", "odd"):
            for user in (self.alice, self.bob):
                self.ask("getSong", user=user.name, id=str(titles[0].id))  # makes the client
                ClientPrefs.update(format=form).execute()
                prefs = ClientPrefs.get(user=user, client_name="tests")
                visible = [t for t in titles if t.readable_by(user)]
                self.assertEqual(len(titles) - len(visible), 0 if user.admin else 1)
                alone = {
                    str(t.id): json.dumps(Track[t.id].as_subsonic_child(user, prefs), sort_keys=True)
                    for t in visible
                }
                for (endpoint, answer, key), args in lists.items():
                    with self.subTest(endpoint=endpoint, user=user.name, format=form):
                        body, _n = self.ask(endpoint, user=user.name, **args)
                        songs = body[answer][key]
                        self.assertEqual(
                            [json.dumps(song, sort_keys=True) for song in songs],
                            [alone[song["id"]] for song in songs],
                        )
                        self.assertEqual({song["id"] for song in songs}, set(alone))
                        if endpoint == "getPlaylist":
                            order = [*titles, titles[-4], titles[-3]]
                            self.assertEqual(
                                [song["id"] for song in songs],
                                [str(t.id) for t in order if t.readable_by(user)],
                            )
        self.assertIn(1234, [json.loads(song)["size"] for song in alone.values()])

    def test_the_pages_of_a_list_make_the_whole_list(self):
        self.grow(6)
        for endpoint, answer, size, start, args in (
            ("search3", "searchResult3", "songCount", "songOffset", {"query": "Song"}),
            ("getSongsByGenre", "songsByGenre", "count", "offset", {"genre": "Pop"}),
        ):
            def page(count, offset):
                body, _n = self.ask(endpoint, **args, **{size: count, start: offset})
                return [song["title"] for song in body[answer].get("song", [])]

            whole = page(500, 0)
            self.assertEqual(len(whole), 12)
            self.assertEqual([t for at in range(0, 15, 5) for t in page(5, at)], whole)

    def test_an_album_of_a_list_reads_only_what_the_caller_may_see(self):
        artist = Artist.create(name="A")
        plain = Folder.create(root=False, name="p", path="/r/p", parent=self.root)
        covered = Folder.create(
            root=False, name="c", path="/r/c", parent=self.root, cover_art="c.jpg"
        )
        album = Album.create(name="Mixed", artist=artist, cover_md5="ab")
        self.track("1", album, plain, genre="Zouk", year=2005, duration=100)
        self.track("2", album, plain, genre=None, year=None, duration=20)
        self.track("3", album, plain, genre="Ambient", year=2003, has_art=True)
        self.track("4", album, plain, genre="Zouk", created=DAY.replace(year=2024))
        self.track(
            "5", album, covered, genre="Secret", year=1990, owner=self.alice,
            created=DAY.replace(year=2020),
        )
        art = str(Track.get(title="3").id)

        def entry(user):
            body, _n = self.ask("getAlbumList2", user=user, type="alphabeticalByName")
            (found,) = body["albumList2"]["album"]
            return found

        bob = entry("bob")
        self.assertEqual((bob["songCount"], bob["duration"]), (4, 140))
        self.assertEqual(bob["year"], 2001)
        # As met on SQLite, sorted on PostgreSQL: what each always answered.
        # MySQL's order is its keys', which are random here.
        def genres(album):
            found = album["genre"].split(", ")
            return sorted(found) if isinstance(db.obj, MySQLDatabase) else found

        by_rows = isinstance(db.obj, SqliteDatabase)
        self.assertEqual(genres(bob), ["Zouk", "Ambient"] if by_rows else ["Ambient", "Zouk"])
        self.assertEqual(bob["coverArt"], art)
        self.assertEqual(bob["created"], "2024-03-01T00:00:00")
        alice = entry("alice")
        self.assertEqual((alice["songCount"], alice["year"]), (5, 1990))
        self.assertEqual(
            genres(alice),
            ["Zouk", "Ambient", "Secret"] if by_rows else ["Ambient", "Secret", "Zouk"],
        )
        self.assertEqual(alice["coverArt"], str(covered.id))
        self.assertEqual(alice["created"], "2020-03-01T00:00:00")

    def test_a_starred_album_with_no_title_breaks_no_list(self):
        album = Album.create(name="Vide", artist=Artist.create(name="A"))
        StarredAlbum.create(user=self.alice, starred=album, date=DAY)
        body, _n = self.ask("getStarred2")
        (entry,) = body["starred2"]["album"]
        self.assertEqual((entry["songCount"], entry["duration"]), (0, 0))
        for endpoint, args in (
            ("getStarred2", {}),
            ("search3", {"query": "Vide"}),
            ("getAlbum", {"id": str(album.id)}),
        ):
            rv = self.client.get(
                f"/rest/{endpoint}.view",
                query_string=dict(u="alice", p="Alic3", v=self.apiVersion, c="t", **args),
            )
            root = ElementTree.fromstring(rv.data)
            self.assertEqual(root.get("status"), "ok", endpoint)
            found = [e for e in root.iter() if e.tag.endswith("}album")]
            self.assertEqual([e.get("duration") for e in found], ["0"], endpoint)

    def test_a_playlist_s_duration_is_a_number(self):
        self.grow(2)
        playlist = Playlist.create(user=self.alice, name="Mix")
        for n, track in enumerate(Track.select()):
            PlaylistTrack.create(playlist=playlist, track=track, index=n)
        body, _n = self.ask("getPlaylists")
        (entry,) = [p for p in body["playlists"]["playlist"] if p["name"] == "Mix"]
        self.assertEqual((entry["songCount"], entry["duration"]), (4, 40))

    def test_the_artists_of_a_folder_are_listed_once_each(self):
        self.grow(3)
        elsewhere = Folder.create(root=True, name="Other", path="/o")
        everyone = [f"{who} {n:03}" for who in ("Artist", "Guest") for n in range(3)]
        for user, names in (("alice", everyone[:3]), ("bob", everyone)):
            body, _n = self.ask("getArtists", user=user, musicFolderId=self.root.id)
            listed = [a["name"] for i in body["artists"]["index"] for a in i["artist"]]
            self.assertEqual(listed, names, user)
            body, _n = self.ask("getArtists", user=user, musicFolderId=elsewhere.id)
            self.assertFalse(body["artists"].get("index"))

    def test_priming_a_list_marks_nothing_to_save(self):
        self.grow(2)
        tracks = Track.prime_list(Track.select(), self.alice)
        self.assertEqual({len(t.dirty_fields) for t in tracks}, {0})


if __name__ == "__main__":
    unittest.main()
