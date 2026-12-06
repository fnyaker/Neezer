# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The auto-match where it was wrong: names that hold a separator, a candidate
stream that dies on the way, and whole streams
fetched while somebody is waiting for a track. Real ffmpeg, real audio."""

import unittest
from types import SimpleNamespace as NS
from unittest import mock

import requests

from neezer.deezer import audiomatch as am
from neezer.deezer import automatch

from .test_audiomatch import HAVE, DecideTestCase, _FakeDeezer, _Material


class CreditTestCase(unittest.TestCase):
    def _plausible(self, artist, credit, title="The Boxer"):
        track = NS(title=title, artist=NS(name=artist), duration=300)
        return automatch.plausible(
            track, automatch.Candidate("deezer", "1", title, credit, 300)
        )

    def test_an_artist_whose_name_holds_a_separator_is_itself(self):
        for name in ("Simon & Garfunkel", "Tyler, The Creator", "Earth, Wind & Fire",
                     "Kool & The Gang", "X Ambassadors"):
            self.assertTrue(self._plausible(name, name), name)

    def test_a_featured_credit_still_matches_its_main_artist_only(self):
        self.assertTrue(self._plausible("Daft Punk", "Daft Punk feat. Pharrell Williams"))
        self.assertFalse(self._plausible("Simon", "Paul McCartney"))


@unittest.skipUnless(HAVE, "needs numpy and ffmpeg")
class StreamedDecodeTestCase(_Material):
    SONGS = {"master": _Material.SONGS["master"]}

    def test_a_stream_that_dies_on_the_way_is_a_failure_not_a_short_candidate(self):
        with open(self.files["master"], "rb") as fh:
            data = fh.read()
        cut = len(data) // 2  # ~31 s of 62: plenty to decode, not the track

        def dying():
            for i in range(0, cut, 3001):
                yield data[i:i + 3001]
            raise requests.ConnectionError("connection reset by peer")

        with self.assertRaises(requests.ConnectionError):
            am.decode(chunks=dying())

    def test_a_stream_ffmpeg_stopped_reading_is_not_a_failure(self):
        """With -t reached ffmpeg leaves; whatever the source does next (a
        closed connection included) says nothing about what was decoded."""
        with open(self.files["master"], "rb") as fh:
            data = fh.read()

        def endless():
            for i in range(0, len(data), 3001):
                yield data[i:i + 3001]

        got = am.decode(chunks=endless(), seconds=5)
        self.assertAlmostEqual(got.size / am.SR, 5.0, delta=0.2)

    def test_the_features_are_the_same_numbers_as_the_whole_stft(self):
        import numpy as np

        x = samples = am.decode(self.files["master"])
        n = 1 + (x.size - am.N_FFT) // am.HOP
        self.assertGreater(n, 3 * am._FRAME_BLOCK)  # several blocks and a remainder
        idx = np.arange(am.N_FFT)[None, :] + am.HOP * np.arange(n)[:, None]
        win = np.hanning(am.N_FFT).astype(np.float32)
        spec = np.abs(np.fft.rfft(x[idx] * win, axis=1)) ** 2
        lo, hi = am._band_edges(am.N_FFT)
        cs = np.concatenate([np.zeros((n, 1)), np.cumsum(spec, axis=1)], axis=1)
        db = 10.0 * np.log10((cs[:, hi] - cs[:, lo]) / (hi - lo) + 1e-12)
        want = np.maximum(db, db.max() - am.FLOOR_DB).astype(np.float32)
        got = am.features(samples)
        self.assertEqual(got.shape, want.shape)
        self.assertTrue(np.array_equal(got, want))


@unittest.skipUnless(HAVE, "needs numpy and ffmpeg")
class YieldTestCase(DecideTestCase):
    """Inherits DecideTestCase's material; only the gate is looked at here."""

    def test_a_candidate_stream_waits_for_the_foreground_first(self):
        dz = _FakeDeezer(self.archive, self.previews, self.streams, [self._hit("501", duration=63)])
        order = []
        real_resolve = dz.resolve
        dz.resolve = lambda sid, quality=None: (order.append("resolve"), real_resolve(sid))[1]
        with mock.patch(
            "neezer.deezer.workload.quiet_wait", lambda timeout=5.0: order.append("quiet")
        ):
            v = self.automatch.decide(dz, self.track, self.archive)
        self.assertEqual(v.status, "match", v.tried)
        self.assertEqual(order, ["quiet", "resolve"])


# The inherited cases are DecideTestCase's own; they run in their module.
for _name in [n for n in dir(DecideTestCase) if n.startswith("test_")]:
    setattr(YieldTestCase, _name, None)
del DecideTestCase


if __name__ == "__main__":
    unittest.main()
