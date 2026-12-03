# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic API server.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The real MusicBrainz and ListenBrainz behind neezer/openartists.py: an
artist's id from its exact name, then its close artists by name. Run weekly by
the ``network`` workflow, so a changed answer shape shows as a red run instead
of a Flow that quietly stops widening."""

import os
import tempfile
import unittest

from neezer import openartists
from neezer.db import init_database, release_database


class OpenArtistsNetTestCase(unittest.TestCase):
    @classmethod
    def tearDownClass(cls):
        # one client for the class, as for the server's process: MusicBrainz
        # answers 503 to a second call within the same second
        openartists._client = None

    def setUp(self):
        fd, path = tempfile.mkstemp()
        os.close(fd)
        self.addCleanup(os.remove, path)
        init_database("sqlite:///" + path)
        self.addCleanup(release_database)

    def test_an_artist_has_close_artists_by_name(self):
        http = openartists._http()
        mbid = openartists.mbid_of(http, "Nils Frahm")
        # MusicBrainz: "Nils Frahm, German pianist and score composer"
        self.assertEqual(mbid, "d03a54bc-6e07-4c04-a8d4-7fbf2bd07a01")
        names = openartists.listenbrainz_similar(http, mbid)
        self.assertGreaterEqual(len(names), 10)
        self.assertTrue(all(isinstance(n, str) and n for n in names))
        self.assertNotIn(openartists.name_key("Nils Frahm"), {openartists.name_key(n) for n in names})

    def test_a_name_nobody_bears_has_no_id(self):
        self.assertIsNone(openartists.mbid_of(openartists._http(), "Zzqx Nobody Ever Named This 7341"))


if __name__ == "__main__":
    unittest.main()
