# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A picture a source names is fetched from that source's image hosts only
(``providers/pictures.py``): no redirect, never more than the cap, and no other
address is kept with what a screen showed."""

import io
import unittest
from unittest import mock

import requests
import urllib3
from PIL import Image

from neezer import catalogues, hits
from neezer.deezer import youtube as yt

from .testbase import TestBase

HOST = "https://yt3.googleusercontent.com/"
MIB = 1024 * 1024


def image(fmt, size=(40, 40)):
    out = io.BytesIO()
    Image.new("L", size, 90).save(out, fmt)
    return out.getvalue()


class Endless(io.RawIOBase):
    """A body that says ``head`` then never ends; counts what was taken."""

    def __init__(self, head):
        self.head, self.taken = head, 0

    def readable(self):
        return True

    def readinto(self, into):
        if self.taken > 64 * MIB:
            return 0  # a caller that takes it all still comes back
        part = self.head[self.taken : self.taken + len(into)]
        into[:] = part + bytes(len(into) - len(part))
        self.taken += len(into)
        return len(into)


class FetchTestCase(unittest.TestCase):
    def setUp(self):
        self.asked, self.answers = [], {}
        p = mock.patch("requests.adapters.HTTPAdapter.send", self.send)
        p.start()
        self.addCleanup(p.stop)

    def send(self, req, **_kw):
        self.asked.append(req.url)
        status, headers, body = self.answers[req.url]
        said = requests.Response()
        said.status_code, said.url, said.request = status, req.url, req
        said.headers.update(headers)
        said.raw = urllib3.HTTPResponse(
            body=io.BytesIO(body) if isinstance(body, bytes) else body,
            headers=headers, status=status, preload_content=False)
        return said

    def nothing(self, url):
        self.assertEqual(len(yt.fetch_thumbnail(url) or b""), 0, url)

    def test_a_jpeg_as_it_is_and_a_png_as_a_jpeg(self):
        self.answers = {HOST + "a": (200, {}, image("JPEG")), HOST + "b": (200, {}, image("PNG"))}
        self.assertEqual(yt.fetch_thumbnail(HOST + "a"), image("JPEG"))
        self.assertEqual(yt.fetch_thumbnail(HOST + "b")[:3], b"\xff\xd8\xff")

    def test_no_other_host_is_asked(self):
        for url in (
            "https://192.168.1.1/a.jpg", "https://localhost/a.jpg", "https://img.example/a.jpg",
            "https://yt3.googleusercontent.com.img.example/a", "https://yt3.googleusercontent.com@img.example/a",
            "https://yt3.googleusercontent.com:8443/a", "http://yt3.googleusercontent.com/a", "https://[oops/a", None, 3,
        ):
            self.answers[url] = (200, {}, image("JPEG"))
            self.nothing(url)
        self.assertEqual(self.asked, [])

    def test_a_redirect_is_not_followed(self):
        inside = "https://192.168.1.1/secret"
        self.answers = {HOST + "a": (302, {"Location": inside}, b""), inside: (200, {}, image("JPEG"))}
        self.nothing(HOST + "a")
        self.assertEqual(self.asked, [HOST + "a"])

    def test_a_body_too_long_is_left_in_every_format(self):
        for fmt in ("JPEG", "PNG"):
            body = Endless(image(fmt))
            self.answers[HOST + fmt] = (200, {}, body)
            self.nothing(HOST + fmt)
            self.assertLess(body.taken, 5 * MIB, fmt)
            told = Endless(image(fmt))
            self.answers[HOST + fmt] = (200, {"Content-Length": str(5 * MIB)}, told)
            self.nothing(HOST + fmt)
            self.assertLessEqual(told.taken, 64 * 1024, fmt)

    def test_a_small_file_that_opens_into_a_huge_image_is_left(self):
        for fmt in ("JPEG", "PNG"):
            body = image(fmt, (5000, 5000))
            self.assertLess(len(body), MIB)
            self.answers[HOST + fmt] = (200, {}, body)
            self.nothing(HOST + fmt)


class KeptTestCase(TestBase):
    """What a source shows is remembered with the pictures of its own hosts."""

    def provider(self):
        app = self._TestBase__app
        return app, app.providers.get("fake")

    def test_a_hit(self):
        app, fake = self.provider()
        good, bad = "https://img.example/a.jpg", "https://192.168.1.1/a.jpg"
        for ref, url, kept in (("t1", good, good), ("t2", bad, None)):
            hits.remember(app, fake, [{"ref": ref, "title": "T", "cover_url": url}])
            tid = hits.ids.entity_uuid(fake.id, "track", ref)
            self.assertEqual(hits.recall(app, fake, tid)["cover_url"], kept)
            hits._kept.clear()  # from the disk too
            self.assertEqual(hits.recall(app, fake, tid)["cover_url"], kept)

    def test_an_album_or_an_artist_of_a_page(self):
        app, fake = self.provider()
        good, bad = "https://img.example/a.jpg", "https://192.168.1.1/a.jpg"
        with app.app_context(), mock.patch.object(catalogues, "_others", lambda user=None: [fake]):
            for ref, url, kept in (("al1", good, good), ("al2", bad, None)):
                key = catalogues.listed(fake.id, "album", ref, url)
                self.assertEqual(catalogues.entry(None, key)[3], kept)
            # Written before the hosts were checked, or by the background job.
            key = catalogues.shown(fake.id, "album", "al3")
            catalogues._keep(key, ("album", fake.id, "al3", bad))
            self.assertIsNone(catalogues.entry(None, key)[3])


if __name__ == "__main__":
    unittest.main()
