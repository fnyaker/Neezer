# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The public link to ONE track (neezer/webui/trackshare.py).

The link is a capability: a copy of the table opens nothing, the token carries
an HMAC under the app's secret, a revocation is dead on the very next public
request, and the public side never asks a provider. What these tests pin, with
numbers: the page is one small HTML response with the Open Graph/oEmbed tags a
messaging app reads, the stream is Opus (never the archived FLAC, never an MP3),
and the stream limiter answers 429 after its window.
"""

import gzip
import html
import io
import json
import os
import re
import shutil
import subprocess
import tempfile
import time
import unittest
from datetime import timedelta
from html.parser import HTMLParser
from unittest import mock

from neezer.config import DefaultConfig
from neezer.db import TrackShare, User, now, release_database
from neezer.managers.user import UserManager
from neezer.web import create_application

from .test_deezer import count_statements


def _jpeg():
    """A real, tiny JPEG — the only shape ``covers.is_valid_cover`` accepts."""
    from PIL import Image

    buf = io.BytesIO()
    Image.new("RGB", (12, 12), "white").save(buf, "JPEG")
    return buf.getvalue()


def _flac(path, seconds=2):
    """A real FLAC, so the transcode is ffmpeg's answer and not a stub's."""
    os.makedirs(os.path.dirname(path), exist_ok=True)
    subprocess.run(
        [
            "ffmpeg",
            "-v",
            "0",
            "-f",
            "lavfi",
            "-i",
            f"sine=frequency=440:duration={seconds}",
            "-c:a",
            "flac",
            "-y",
            path,
        ],
        check=True,
        timeout=60,
    )


#: The C0 controls and DEL: a row may carry them, a page or a header may not.
_CONTROLS = re.compile(r"[\x00-\x1f\x7f]")


class _Markup(HTMLParser):
    """A page as a browser reads it: its elements, their attributes, and the text
    of the elements named in ``text_of``.

    The XSS test asserts on THIS, not on substrings: a title that broke out of an
    attribute would add an element or an ``on*`` handler here, and one that was
    merely escaped would read back as the same text (``convert_charrefs``).
    """

    def __init__(self, text_of=("h1",)):
        super().__init__(convert_charrefs=True)
        self.tags = []
        self.texts = {}
        self._wanted = set(text_of)
        self._capturing = None

    def handle_starttag(self, tag, attrs):
        self.tags.append((tag, dict(attrs)))
        if tag in self._wanted:
            self._capturing = tag
            self.texts.setdefault(tag, "")

    def handle_endtag(self, tag):
        if tag == self._capturing:
            self._capturing = None

    def handle_data(self, data):
        if self._capturing:
            self.texts[self._capturing] += data


class _TrackShareBase(unittest.TestCase):
    def setUp(self):
        self.__db = tempfile.mkstemp()
        self.__dir = tempfile.mkdtemp()
        self.archive = tempfile.mkdtemp()

        db_path = self.__db[1]
        cache = self.__dir

        class Config(DefaultConfig):
            TESTING = True

            def __init__(self):
                super().__init__()
                self.BASE = dict(self.BASE, database_uri="sqlite:///" + db_path)
                self.WEBAPP = dict(
                    self.WEBAPP, cache_dir=cache, mount_webui=True, mount_api=True
                )

        self.app = create_application(Config())
        UserManager.add("alice", "Alic3")
        UserManager.add("bob", "B0bbb")
        self.alice = User.get(name="alice")
        self.bob = User.get(name="bob")

        from neezer.webui.trackshare import _clear_limiters

        _clear_limiters()

        self.owner = self.app.test_client()
        self.owner.post("/api/login", json={"username": "alice", "password": "Alic3"})
        self.other = self.app.test_client()
        self.other.post("/api/login", json={"username": "bob", "password": "B0bbb"})

    def tearDown(self):
        release_database()
        shutil.rmtree(self.__dir, ignore_errors=True)
        shutil.rmtree(self.archive, ignore_errors=True)
        os.close(self.__db[0])
        os.remove(self.__db[1])

    # -- fixtures ------------------------------------------------------------

    def _deezer_track(self, sng_id, title="Deezer Song", archived=True, artist=None, album=None):
        from neezer.deezer import library

        root = library.get_root_folder(self.archive)
        t = library.upsert_track(
            {
                "SNG_ID": sng_id,
                "SNG_TITLE": title,
                "ART_NAME": "Artiste Test" if artist is None else artist,
                "ART_ID": "400",
                "ALB_TITLE": "Album Test" if album is None else album,
                "ALB_ID": "410",
                "DURATION": "200",
                "TRACK_NUMBER": "1",
                "DISK_NUMBER": "1",
            },
            root,
        )
        if archived:
            _flac(t.path)
            t.last_modification = 1700000000
            t.has_art = True
            t.save()
            library.save_album_cover(t.folder, _jpeg())
        return t

    def _local_track(self, title, owner=None):
        from neezer.deezer import library, local

        root = library.get_root_folder(self.archive)
        folder = os.path.join(self.archive, "Local", title.replace(" ", "_"))
        os.makedirs(folder, exist_ok=True)
        path = os.path.join(folder, "song.flac")
        _flac(path)

        class FakeTag:
            artist = "Local Band"
            albumartist = None
            album = "Demo"
            genre = "Indie"
            disc = 1
            track = 1
            year = None
            length = 2.0
            bitrate = 900000
            images = []

        FakeTag.title = title
        orig = local._load_tag
        local._load_tag = lambda p: FakeTag() if p == path else None
        try:
            return local.import_local_file(path, root, owner=owner)
        finally:
            local._load_tag = orig

    def _make_link(self, client, track, body=None):
        r = client.post(f"/api/track/{track.id}/share", json=body or {})
        self.assertEqual(r.status_code, 200, r.get_json())
        return r.get_json()["link"]

    def _public(self):
        return self.app.test_client()


@unittest.skipUnless(shutil.which("ffmpeg"), "ffmpeg is required for the Opus stream")
class TrackShareTestCase(_TrackShareBase):
    def test_a_visitor_s_encode_is_reniced_and_waits_for_nobody(self):
        from neezer.deezer import workload
        from neezer.webui import formats

        track = self._deezer_track("150")
        token = self._make_link(self.owner, track)["token"]
        with mock.patch.object(formats, "_pool") as pool, mock.patch.object(
            formats.subprocess, "Popen"
        ) as popen, mock.patch.object(workload, "renice_child") as reniced, mock.patch.object(
            workload, "quiet_wait"
        ) as waited:
            pool.submit.side_effect = lambda fn, *a: fn(*a)
            for query in ("q=AAC_128&ready=1", "q=MP3_192"):
                self._public().get(f"/api/shared/track/{token}/stream?{query}")
            self.addCleanup(formats._failed.clear)
            self.assertEqual((popen.call_count, reniced.call_count, waited.call_count), (2, 2, 0))

    # -- the owner's lifecycle ----------------------------------------------

    def test_owner_creates_reads_and_revokes_a_link(self):
        t = self._deezer_track("101")
        self.assertIsNone(self.owner.get(f"/api/track/{t.id}/share").get_json()["link"])
        link = self._make_link(self.owner, t)
        rid, mac = link["token"].split(".")
        self.assertEqual(len(mac), 24)  # a token, not the bare row id
        self.assertNotEqual(mac, "0" * 24)
        self.assertEqual(link["url"], f"/t/{link['token']}")
        self.assertIsNotNone(link["expires"])
        self.assertIsNotNone(link["created"])
        # One live link per track: asking again hands the same one back.
        again = self._make_link(self.owner, t)
        self.assertEqual(again["token"], link["token"])
        self.assertEqual(TrackShare.select().count(), 1)
        # The public page works, then the cut kills it on the very next one.
        self.assertEqual(self._public().get(link["url"]).status_code, 200)
        self.assertEqual(
            self.owner.delete(f"/api/track/{t.id}/share").get_json(), {"revoked": 1}
        )
        self.assertEqual(self._public().get(link["url"]).status_code, 404)
        self.assertIsNone(self.owner.get(f"/api/track/{t.id}/share").get_json()["link"])
        # A new link is a NEW id and mac: the old one stays dead.
        fresh = self._make_link(self.owner, t)
        self.assertNotEqual(fresh["id"], link["id"])
        self.assertEqual(self._public().get(f"/t/{link['token']}").status_code, 404)
        self.assertEqual(self._public().get(fresh["url"]).status_code, 200)

    def test_a_forged_expired_or_disabled_link_is_the_same_404(self):
        t = self._deezer_track("102")
        link = self._make_link(self.owner, t)
        rid, mac = link["token"].split(".")
        forged = rid + "." + ("A" * 24)
        if forged == link["token"]:
            forged = rid + "." + ("B" * 24)
        for path in (
            f"/t/{forged}",
            f"/api/shared/track/{forged}/cover",
            f"/api/shared/track/{forged}/stream",
        ):
            r = self._public().get(path)
            self.assertEqual(r.status_code, 404, path)
            self.assertEqual(r.headers.get("X-Robots-Tag"), "noindex, nofollow")
            self.assertEqual(r.headers.get("Cache-Control"), "no-store")

        # Expiry and the owner's disabled flag both read as the same dead link.
        TrackShare.update(expires=now() - timedelta(seconds=1)).where(
            TrackShare.id == link["id"]
        ).execute()
        self.assertEqual(self._public().get(link["url"]).status_code, 404)
        TrackShare.update(expires=None).where(TrackShare.id == link["id"]).execute()
        User.update(disabled=now()).where(User.id == self.alice.id).execute()
        self.assertEqual(self._public().get(link["url"]).status_code, 404)

    def test_one_track_only_and_no_enumeration(self):
        a = self._deezer_track("103", title="Partagée")
        b = self._deezer_track("104", title="Jamais partagée")
        link = self._make_link(self.owner, a)
        page = self._public().get(link["url"]).get_data(as_text=True)
        self.assertIn("Partagée", page)
        self.assertNotIn("Jamais partagée", page)
        # No route accepts a media id from the visitor: a sibling is unreachable.
        self.assertEqual(
            self._public()
            .get(f"/api/shared/track/{link['token']}/stream/{b.id}")
            .status_code,
            404,
        )
        self.assertEqual(
            self._public()
            .get(f"/api/shared/track/{link['token']}/cover/{b.id}")
            .status_code,
            404,
        )

    def test_a_private_upload_of_somebody_else_is_neither_shared_nor_served(self):
        theirs = self._local_track("Privé de Bob", owner=self.bob)
        r = self.owner.post(f"/api/track/{theirs.id}/share", json={})
        self.assertEqual(r.status_code, 404)
        self.assertEqual(TrackShare.select().count(), 0)
        # Alice's own upload is hers to publish, and the public link serves it.
        mine = self._local_track("Mon upload", owner=self.alice)
        link = self._make_link(self.owner, mine)
        self.assertEqual(self._public().get(link["url"]).status_code, 200)

    def test_the_list_only_shows_the_callers_live_links(self):
        a = self._deezer_track("105", title="À Alice")
        b = self._deezer_track("106", title="À Bob")
        alice_link = self._make_link(self.owner, a)
        bob_link = self._make_link(self.other, b)

        mine = self.owner.get("/api/track-shares")
        self.assertEqual(mine.status_code, 200)
        links = mine.get_json()["links"]
        self.assertEqual([row["id"] for row in links], [alice_link["id"]])
        self.assertEqual(links[0]["track"]["title"], "À Alice")
        self.assertEqual(links[0]["track"]["artist"], "Artiste Test")
        self.assertNotIn(bob_link["id"], [row["id"] for row in links])

        # Somebody else's link reads as not found, and stays alive.
        self.assertEqual(
            self.owner.delete(f"/api/track-shares/{bob_link['id']}").status_code, 404
        )
        self.assertEqual(self._public().get(bob_link["url"]).status_code, 200)
        self.assertEqual(
            self.other.delete(f"/api/track-shares/{bob_link['id']}").status_code, 200
        )
        self.assertEqual(self._public().get(bob_link["url"]).status_code, 404)

    def test_an_unarchived_track_never_creates_a_link(self):
        t = self._deezer_track("107", archived=False)
        r = self.owner.post(f"/api/track/{t.id}/share", json={})
        self.assertIn(r.status_code, (409, 502, 503), r.get_json())
        self.assertEqual(TrackShare.select().count(), 0)

    # -- the public page -----------------------------------------------------

    def test_the_page_carries_the_preview_and_stays_cheap(self):
        t = self._deezer_track("108", title="Un titre avec un nom très long pour l'aperçu")
        link = self._make_link(self.owner, t)
        public = self._public()
        with count_statements() as stmts:
            r = public.get(link["url"])
        page = r.get_data(as_text=True)
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.headers.get("Content-Type"), "text/html; charset=utf-8")
        self.assertEqual(r.headers.get("Cache-Control"), "no-store")
        self.assertEqual(r.headers.get("X-Robots-Tag"), "noindex, nofollow")
        self.assertEqual(r.headers.get("Referrer-Policy"), "no-referrer")
        self.assertIn("og:type' content='music.song", page)
        self.assertIn("og:title", page)
        self.assertIn("og:image", page)
        self.assertIn("og:audio", page)
        self.assertIn("audio/ogg", page)
        self.assertIn("music:duration", page)
        self.assertIn("twitter:player", page)
        self.assertIn("application/json+oembed", page)
        # The player: play, seek, volume, the loudness level (« Élevée » by
        # default) and the download, all in the one response.
        for marker in ("id=play", "id=seek", "id=vol", "id=mute", "id=norm", "id=dl", "Élevée"):
            self.assertIn(marker, page)
        self.assertNotIn(self.archive, page)
        self.assertNotIn("ffmpeg", page.lower())
        self.assertNotIn("deezer.com", page.lower())
        # A preview card AND a whole minimal player (seek, volume, loudness,
        # download, Media Session, the cover's ground), in one response:
        # measured 25 060 B raw / 8 062 B gzip (was 12 390 / 4 096 for the
        # play-only page).
        raw = len(r.data)
        packed = len(gzip.compress(r.data))
        # 26.5 kB until the page chose its format (formats.js, 26.9 kB measured).
        self.assertLessEqual(raw, 28_000, f"{raw} B raw")
        self.assertLessEqual(packed, 9_000, f"{packed} B gzip")  # 8 709 measured
        # 7: the switch « Téléchargement depuis les liens publics » is one
        # more SELECT (Meta), read so a page never shows a refused button.
        self.assertLessEqual(sum(stmts.values()), 7, stmts)
        # The inline script is allowed by ITS response's nonce, not by a blanket
        # 'unsafe-inline'.
        nonce = re.search(r"script-src 'nonce-([^']+)'", r.headers["Content-Security-Policy"])
        self.assertIsNotNone(nonce)
        self.assertIn(f"<script nonce='{nonce.group(1)}'>", page)
        self.assertNotIn("script-src 'unsafe-inline'", r.headers["Content-Security-Policy"])

    #: Every shape a name field can carry. The public page reads rows the
    #: owner's library filled from a provider, so these are what a stranger must
    #: never be able to turn into markup — the question the 12 Semgrep findings
    #: asked of this page, answered by this test.
    HOSTILE_NAMES = (
        "<script>alert(1)</script>",
        '"><img src=x onerror=alert(1)>',
        "</title><script>alert(2)</script>",
        "javascript:alert(3)",
        "titre\x00\x07\x1b[31mfin",
    )

    def test_hostile_names_never_become_markup_anywhere(self):
        """The page, its preview tags, its oEmbed and the JSON keep a hostile
        name as TEXT.

        Five shapes go through title, artist and album: a script tag, an
        attribute breakout, a ``</title>`` close, a ``javascript:`` URL and C0
        controls. The H1 reads the name back (so the escaping is real, not a
        blanking), the parsed page has no element or ``on*`` attribute the name
        could have added, the oEmbed's ``html`` carries it escaped, and the
        owner's list stays JSON. The public page never carries an account name —
        that is why these three fields are the whole surface.
        """
        public = self._public()
        for index, name in enumerate(self.HOSTILE_NAMES):
            t = self._deezer_track(
                str(700 + index), title=name, artist=name, album=name
            )
            link = self._make_link(self.owner, t)
            clean = _CONTROLS.sub("", name)
            shown = html.escape(clean, quote=True)
            for url in (link["url"], link["url"] + "?embed=1"):
                r = public.get(url)
                self.assertEqual(r.status_code, 200)
                page = r.get_data(as_text=True)
                parsed = _Markup()
                parsed.feed(page)
                names = [tag for tag, _ in parsed.tags]
                self.assertEqual(names.count("script"), 2, names)  # ours, nonce'd
                self.assertEqual(parsed.texts["h1"], clean)
                # The page's own cover is the only image it may carry, and no
                # element may carry an inline handler.
                self.assertLessEqual(names.count("img"), 1, names)
                self.assertNotIn("iframe", names)
                for tag, attrs in parsed.tags:
                    for attr in attrs:
                        self.assertFalse(attr.startswith("on"), (tag, attrs))
                self.assertEqual(page.count("</title>"), 1)
                self.assertNotIn("</title><script", page)
                self.assertNotIn("\x00", page)
                self.assertNotIn("\x07", page)
                self.assertNotIn("\x1b", page)
                # The name is still shown, escaped — a repair, not a deletion.
                self.assertIn(shown, page)
                for meta in re.findall(r"<meta\b[^>]*>", page):
                    self.assertNotIn("<", meta[5:], meta)
            # oEmbed: the name is text inside the iframe markup, never markup.
            r = public.get("/api/oembed", query_string={"url": link["url"]})
            self.assertEqual(r.status_code, 200)
            body = r.get_json()
            self.assertEqual(body["title"], clean)
            snippet = _Markup(text_of=())
            snippet.feed(body["html"])
            self.assertEqual([tag for tag, _ in snippet.tags], ["iframe"], body["html"])
            attrs = snippet.tags[0][1]
            self.assertEqual(attrs["title"], clean)
            self.assertEqual(
                set(attrs),
                {"width", "height", "src", "title", "loading", "frameborder", "allow"},
                attrs,
            )
            self.assertNotIn("<img", body["html"])
            # The owner's list is JSON, whatever the title holds: the value is
            # the row's text, and the wire form escapes the controls.
            listed = self.owner.get("/api/track-shares")
            self.assertEqual(listed.mimetype, "application/json")
            # A NUL never enters (``jsonbody``).
            self.assertIn(
                name.replace("\0", ""), [row["track"]["title"] for row in listed.get_json()["links"]]
            )
            self.assertNotIn("\x00", listed.get_data(as_text=True))

    def test_a_dead_link_is_the_same_calm_page_whatever_the_cause(self):
        t = self._deezer_track("109")
        link = self._make_link(self.owner, t)
        public = self._public()
        live = public.get(link["url"]).get_data(as_text=True)
        self.owner.delete(f"/api/track/{t.id}/share")
        revoked = public.get(link["url"])
        malformed = public.get("/t/not-a-token")
        mac = link["token"].split(".")[1]
        forged_mac = "B" * 24 if mac != "B" * 24 else "C" * 24
        forged = public.get("/t/" + link["token"].split(".")[0] + "." + forged_mac)
        for r in (revoked, malformed, forged):
            self.assertEqual(r.status_code, 404)
            self.assertNotEqual(r.get_data(as_text=True), live)
            self.assertIn("Ce lien n’est plus valide.", r.get_data(as_text=True))
        self.assertEqual(revoked.get_data(), malformed.get_data())
        self.assertEqual(revoked.get_data(), forged.get_data())

    def test_the_cover_is_a_resized_jpeg_of_the_archived_art(self):
        t = self._deezer_track("110")
        link = self._make_link(self.owner, t)
        r = self._public().get(f"/api/shared/track/{link['token']}/cover?w=400")
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.headers.get("Content-Type"), "image/jpeg")
        from PIL import Image

        self.assertLessEqual(Image.open(io.BytesIO(r.data)).width, 400)
        self.assertGreater(len(r.data), 0)
        r.close()

    def test_oembed_describes_the_embed_and_refuses_other_urls(self):
        t = self._deezer_track("111", title="Titre oEmbed")
        link = self._make_link(self.owner, t)
        page = self._public()
        url = "http://localhost" + link["url"]
        r = page.get("/api/oembed", query_string={"url": url})
        self.assertEqual(r.status_code, 200)
        body = r.get_json()
        self.assertEqual(body["version"], "1.0")
        self.assertEqual(body["type"], "rich")
        self.assertEqual(body["provider_name"], "Neezer")
        self.assertIn("Titre oEmbed", body["title"])
        self.assertIn("<iframe", body["html"])
        self.assertIn("embed=1", body["html"])
        self.assertEqual(body["width"], 480)
        self.assertEqual(body["height"], 180)
        self.assertIn("thumbnail_url", body)
        # The endpoint parses OUR page shape; it never fetches the URL.
        self.assertEqual(
            page.get("/api/oembed", query_string={"url": "https://example.test/x"}).status_code,
            404,
        )
        self.assertEqual(
            page.get(
                "/api/oembed",
                query_string={"url": "https://example.test/t/" + link["token"] + "?x=1"},
            ).status_code,
            404,
        )
        self.assertEqual(
            page.get(
                "/api/oembed",
                query_string={"url": url, "format": "xml"},
            ).status_code,
            501,
        )
        self.owner.delete(f"/api/track/{t.id}/share")
        self.assertEqual(page.get("/api/oembed", query_string={"url": url}).status_code, 404)

    # -- the stream ----------------------------------------------------------

    def test_the_stream_is_opus_and_never_the_flac_or_an_mp3(self):
        t = self._deezer_track("112")
        link = self._make_link(self.owner, t)
        # No provider call is even reachable from the public side.
        with mock.patch(
            "neezer.deezer.archive.ensure_archived",
            side_effect=AssertionError("the public stream asked a provider"),
        ):
            r = self._public().get(
                f"/api/shared/track/{link['token']}/stream?q=OPUS_128"
            )
            self.assertEqual(r.status_code, 200)
            body = r.data
        self.assertEqual(r.headers.get("Content-Type"), "audio/ogg")
        self.assertTrue(body.startswith(b"OggS"), body[:8])
        self.assertFalse(body.startswith(b"fLaC"))
        self.assertFalse(body.startswith(b"ID3"))
        self.assertNotIn(b"audio/mpeg", r.headers.get("Content-Type", "").encode())
        # The second answer is the cached FILE, so a player can seek it.
        again = self._public().get(
            f"/api/shared/track/{link['token']}/stream?q=OPUS_128"
        )
        self.assertEqual(again.status_code, 200)
        self.assertEqual(again.headers.get("Accept-Ranges"), "bytes")
        self.assertEqual(again.data[:4], b"OggS")
        self.assertEqual(again.headers.get("Cache-Control"), "no-store")
        rng = self._public().get(
            f"/api/shared/track/{link['token']}/stream?q=OPUS_128",
            headers={"Range": "bytes=0-99"},
        )
        self.assertEqual(rng.status_code, 206)
        self.assertTrue(rng.headers.get("Content-Range", "").startswith("bytes 0-99/"))
        self.assertEqual(len(rng.data), 100)
        r.close()
        again.close()
        rng.close()

    def test_a_browser_with_no_opus_is_sent_what_it_plays(self):
        """``?q=``, decided by the page that measured itself (formats.js)."""
        t = self._deezer_track("171")
        url = f"/api/shared/track/{self._make_link(self.owner, t)['token']}/stream"
        public = self._public()
        for q, mime in (("AAC_128", "audio/mp4"), ("MP3_192", "audio/mpeg")):
            deadline = time.monotonic() + 120
            while public.get(f"{url}?q={q}&ready=1").get_json()["ready"] != "ready":
                self.assertLess(time.monotonic(), deadline)
                time.sleep(0.05)
            r = public.get(f"{url}?q={q}", headers={"Range": "bytes=0-7"})
            self.assertEqual((r.status_code, r.mimetype, len(r.data)), (206, mime, 8))
            self.assertEqual(r.headers["Cache-Control"], "no-store")
        self.assertEqual(public.get(f"{url}?q=FLAC").data[:4], b"fLaC")
        # Anything else is the Opus it always was.
        self.assertEqual(public.get(f"{url}?q=MP3_999999").data[:4], b"OggS")
        r = public.get("/api/shared/probe")
        self.assertEqual((r.status_code, len(r.data)), (200, 192 * 1024))

    def test_the_stream_limiter_stops_a_burst(self):
        from neezer.webui import trackshare

        t = self._deezer_track("113")
        link = self._make_link(self.owner, t)
        public = self._public()
        path = f"/api/shared/track/{link['token']}/stream"
        old = trackshare._stream_limiter.max_requests
        trackshare._stream_limiter.max_requests = 2
        try:
            self.assertEqual(public.get(path).status_code, 200)
            self.assertEqual(public.get(path).status_code, 200)
            third = public.get(path)
            self.assertEqual(third.status_code, 429)
            self.assertEqual(third.headers.get("Cache-Control"), "no-store")
            self.assertGreaterEqual(int(third.headers["Retry-After"]), 1)
        finally:
            trackshare._stream_limiter.max_requests = old

    def test_a_custom_ttl_is_bounded_and_null_means_forever(self):
        t = self._deezer_track("114")
        # The sheet's default is a month.
        link = self._make_link(self.owner, t)
        self.assertIsNotNone(link["expires"])
        # Explicit null is the owner asking for a permanent link.
        self.owner.delete(f"/api/track/{t.id}/share")
        forever = self._make_link(self.owner, t, {"ttl": None})
        self.assertIsNone(forever["expires"])
        # Junk and out-of-range values are refused, and create nothing.
        self.owner.delete(f"/api/track/{t.id}/share")
        for body in ({"ttl": 10}, {"ttl": "soon"}, {"ttl": 10**12}):
            r = self.owner.post(f"/api/track/{t.id}/share", json=body)
            self.assertEqual(r.status_code, 400, body)
        self.assertEqual(
            TrackShare.select().where(TrackShare.revoked.is_null(True)).count(), 0
        )


class TrackShareSchemaTestCase(unittest.TestCase):
    """The track_share table's two cascades, on SQLite (the external module
    proves the same shape on a real PostgreSQL and MySQL)."""

    def setUp(self):
        self.__db = tempfile.mkstemp()
        self.__dir = tempfile.mkdtemp()
        db_path, cache_dir = self.__db[1], self.__dir

        class Config(DefaultConfig):
            TESTING = True

            def __init__(self):
                super().__init__()
                self.BASE = dict(self.BASE, database_uri="sqlite:///" + db_path)
                self.WEBAPP = dict(self.WEBAPP, cache_dir=cache_dir)

        self.app = create_application(Config())
        UserManager.add("alice", "Alic3", admin=True)
        self.alice = User.get(name="alice")

    def tearDown(self):
        release_database()
        shutil.rmtree(self.__dir, ignore_errors=True)
        os.close(self.__db[0])
        os.remove(self.__db[1])

    def test_a_deleted_track_or_account_takes_its_links_with_it(self):
        from neezer.deezer import library

        root = library.get_root_folder(self.__dir)
        t = library.upsert_track(
            {
                "SNG_ID": "200",
                "SNG_TITLE": "T",
                "ART_NAME": "A",
                "ART_ID": "401",
                "ALB_TITLE": "B",
                "ALB_ID": "411",
                "DURATION": "10",
                "TRACK_NUMBER": "1",
                "DISK_NUMBER": "1",
            },
            root,
        )
        TrackShare.create(id="a" * 16, track=t, user=self.alice)
        TrackShare.create(id="b" * 16, track=t, user=self.alice)
        self.assertEqual(TrackShare.select().count(), 2)
        t.delete_instance()
        self.assertEqual(TrackShare.select().count(), 0)

        t2 = library.upsert_track(
            {
                "SNG_ID": "201",
                "SNG_TITLE": "T2",
                "ART_NAME": "A",
                "ART_ID": "401",
                "ALB_TITLE": "B",
                "ALB_ID": "411",
                "DURATION": "10",
                "TRACK_NUMBER": "2",
                "DISK_NUMBER": "1",
            },
            root,
        )
        TrackShare.create(id="c" * 16, track=t2, user=self.alice)
        self.alice.delete_instance()
        self.assertEqual(TrackShare.select().count(), 0)


@unittest.skipUnless(shutil.which("ffmpeg"), "ffmpeg is required for the public download")
class TrackSharePlayerTestCase(_TrackShareBase):
    """The player the public page became (2026-12): the loudness the page is
    handed, the seek slice, the download and its admin switch."""

    def _ffprobe(self, data, suffix=".mp3"):
        # mutagen, the server's own tag library, not ffprobe: the image (and its
        # CI job) ships ffmpeg alone. The answer keeps ffprobe's JSON shape.
        import io

        from mutagen.mp3 import MP3
        from mutagen.oggopus import OggOpus

        audio = MP3(io.BytesIO(data)) if suffix == ".mp3" else OggOpus(io.BytesIO(data))
        codec = "mp3" if suffix == ".mp3" else "opus"
        streams = [{"codec_type": "audio", "codec_name": codec, "bit_rate": str(audio.info.bitrate or 0)}]
        tags = {}
        if codec == "mp3" and audio.tags is not None:
            for frame, name in (("TIT2", "title"), ("TPE1", "artist"), ("TALB", "album")):
                if frame in audio.tags:
                    tags[name] = str(audio.tags[frame].text[0])
            streams += [
                {"codec_type": "video", "codec_name": "mjpeg", "disposition": {"attached_pic": 1}}
                for _pic in audio.tags.getall("APIC")
            ]
        return {"streams": streams, "format": {"duration": str(audio.info.length), "tags": tags}}

    def _audio_attrs(self, page):
        doc = _Markup()
        doc.feed(page)
        return next(attrs for tag, attrs in doc.tags if tag == "audio")

    def test_the_page_hands_the_player_the_tracks_loudness(self):
        t = self._deezer_track("301")
        t.gain = -8.4
        t.save()
        link = self._make_link(self.owner, t)
        page = self._public().get(link["url"]).get_data(as_text=True)
        audio = self._audio_attrs(page)
        self.assertEqual(audio["data-gain"], "-8.40")
        self.assertEqual(audio["preload"], "none")
        self.assertNotIn("src", audio)  # still zero audio bytes until play
        # A loudness never measured is handed as nothing: never invent a gain.
        t.gain = None
        t.save()
        page = self._public().get(link["url"]).get_data(as_text=True)
        self.assertEqual(self._audio_attrs(page)["data-gain"], "")
        # « Élevée » is the level checked by default.
        self.assertIn("data-l='high' aria-checked='true'", page)
        self.assertIn("data-l='off' aria-checked='false'", page)

    def test_the_pages_loudness_model_is_the_apps(self):
        """The page has no bundler: its model is a copy, held equal here to
        webapp/src/lib/audio/loudness.js (the app's own)."""
        from neezer.webui import trackshare

        with open(
            os.path.join(os.path.dirname(__file__), "..", "webapp", "src", "lib", "audio", "loudness.js"),
            encoding="utf-8",
        ) as fh:
            src = fh.read()
        self.assertIn(f"RG_REFERENCE = {trackshare.RG_REFERENCE};", src)
        self.assertIn(f"GAIN_MIN_DB = {trackshare.GAIN_MIN_DB};", src)
        self.assertIn(f"GAIN_MAX_DB = {trackshare.GAIN_MAX_DB};", src)
        table = re.search(r"NORM_OFFSET = \{ (.*?) \};", src).group(1)
        for level, offset in trackshare.NORM_OFFSET.items():
            self.assertIn(f"{level}: {offset}", table.split(", "))
        limiter = json.loads(
            re.sub(r"(\w+):", r'"\1":', re.search(r"LIMITER = (\{.*?\});", src).group(1))
        )
        for key, value in limiter.items():
            text = f"{value:g}".replace("0.", ".", 1) if 0 < value < 1 else f"{value:g}"
            self.assertIn(f"l.{key}.value={text};", trackshare._SCRIPT)
        self.assertIn('"ref":18.4', trackshare._SCRIPT)
        self.assertIn('"def":"high"', trackshare._SCRIPT)

    def test_the_csp_lets_the_page_ask_only_its_own_routes(self):
        t = self._deezer_track("302")
        link = self._make_link(self.owner, t)
        csp = self._public().get(link["url"]).headers["Content-Security-Policy"]
        self.assertIn("connect-src 'self'", csp)
        self.assertIn("media-src 'self'", csp)
        self.assertIn("default-src 'none'", csp)

    def test_the_ground_carries_the_covers_own_colour(self):
        from neezer.webui import trackshare

        # The port of lib/coverpalette.js#analyse: the most present 4-bit
        # bucket's mean, and lib/color.js#levelFactor on the average.
        found = trackshare.analyse_palette([(200, 20, 20)] * 30 + [(10, 10, 200)] * 10)
        self.assertEqual(found["dominant"], (200, 20, 20))
        self.assertEqual(found["average"], (152, 18, 65))
        self.assertAlmostEqual(trackshare._level_factor((255, 255, 255)), 0.65)
        self.assertAlmostEqual(trackshare._level_factor((10, 10, 10)), 1.5)
        self.assertAlmostEqual(trackshare._level_factor((100, 100, 100)), 1.0)
        t = self._deezer_track("303")  # a white 12 px sleeve
        link = self._make_link(self.owner, t)
        page = self._public().get(link["url"]).get_data(as_text=True)
        self.assertIn("--tint:rgba(255,255,255,.55);--lvl:0.65", page)

    def test_a_seek_into_the_cold_stream_is_a_slice_from_there(self):
        t = self._deezer_track("304")
        link = self._make_link(self.owner, t)
        public = self._public()
        r = public.get(f"/api/shared/track/{link['token']}/stream?start=1")
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.headers.get("X-NS-Start"), "1.000")
        self.assertEqual(r.mimetype, "audio/ogg")
        self.assertEqual(r.headers.get("X-Robots-Tag"), "noindex, nofollow")
        info = self._ffprobe(r.data, ".ogg")
        self.assertAlmostEqual(float(info["format"]["duration"]), 1.0, delta=0.15)
        for bad in ("x", "-1", "nan", "inf"):
            r = public.get(f"/api/shared/track/{link['token']}/stream?start={bad}")
            self.assertEqual(r.status_code, 400, bad)
            self.assertEqual(r.headers.get("Cache-Control"), "no-store")

    def test_the_download_is_a_tagged_mp3_of_the_archived_file(self):
        t = self._deezer_track("305", title="Été à Paris")
        link = self._make_link(self.owner, t)
        path = f"/api/shared/track/{link['token']}/download"
        public = self._public()
        with mock.patch(
            "neezer.deezer.archive.ensure_archived",
            side_effect=AssertionError("the public download asked a provider"),
        ), mock.patch("neezer.deezer.workload.renice_child") as reniced:
            head = public.head(path)
            self.assertEqual(head.status_code, 200)
            self.assertEqual(head.data, b"")
            self.assertNotEqual(head.headers.get("Content-Length"), "0")
            reniced.assert_not_called()  # a HEAD encodes nothing
            r = public.get(path)
            body = r.data
            self.assertEqual(r.status_code, 200)
            reniced.assert_called_once()  # the encode runs behind a listener
        self.assertEqual(r.mimetype, "audio/mpeg")
        cd = r.headers["Content-Disposition"]
        self.assertTrue(cd.startswith("attachment;"), cd)
        self.assertIn("filename*=UTF-8''Artiste%20Test%20-%20%C3%89t%C3%A9%20%C3%A0%20Paris.mp3", cd)
        self.assertIn('filename="Artiste Test - Ete a Paris.mp3"', cd)
        for name, value in (
            ("Cache-Control", "no-store"),
            ("X-Robots-Tag", "noindex, nofollow"),
            ("Referrer-Policy", "no-referrer"),
        ):
            self.assertEqual(r.headers.get(name), value)
        info = self._ffprobe(body)
        audio = [x for x in info["streams"] if x["codec_type"] == "audio"]
        pics = [x for x in info["streams"] if x.get("disposition", {}).get("attached_pic")]
        self.assertEqual(audio[0]["codec_name"], "mp3")
        self.assertEqual(int(audio[0]["bit_rate"]), 320000)
        self.assertEqual(len(pics), 1, "the sleeve is the file's front cover")
        tags = {k.lower(): v for k, v in info["format"].get("tags", {}).items()}
        self.assertEqual(tags.get("title"), "Été à Paris")
        self.assertEqual(tags.get("artist"), "Artiste Test")
        self.assertEqual(tags.get("album"), "Album Test")
        self.assertAlmostEqual(float(info["format"]["duration"]), 2.0, delta=0.15)
        # The next one is the cached FILE: a length and byte ranges.
        again = public.get(path)
        self.assertEqual(again.data, body)
        self.assertEqual(int(again.headers["Content-Length"]), len(body))
        again.close()
        rng = public.get(path, headers={"Range": "bytes=0-99"})
        self.assertEqual(rng.status_code, 206)
        self.assertEqual(len(rng.data), 100)
        self.assertEqual(rng.headers.get("Cache-Control"), "no-store")
        rng.close()

    def test_the_download_refuses_what_a_public_route_may_not_do(self):
        from neezer.webui import trackshare

        t = self._deezer_track("306")
        link = self._make_link(self.owner, t)
        path = f"/api/shared/track/{link['token']}/download"
        public = self._public()
        # A forged token, then an expired and a revoked one: 404 at once.
        rid, _mac = link["token"].split(".")
        self.assertEqual(public.get(f"/api/shared/track/{rid}.{'A' * 24}/download").status_code, 404)
        # The file left the disk: a 409 with its cause, never a provider call.
        moved = t.path + ".away"
        os.rename(t.path, moved)
        with mock.patch(
            "neezer.deezer.archive.ensure_archived",
            side_effect=AssertionError("the public download asked a provider"),
        ):
            r = public.get(path)
        self.assertEqual(r.status_code, 409)
        self.assertEqual(r.get_json()["code"], "not-archived")
        os.rename(moved, t.path)
        # Every ffmpeg slot taken: 503 + Retry-After, never a wait for ever.
        with mock.patch("neezer.webui.share._ffmpeg_slots") as slots:
            slots.acquire.return_value = False
            busy = public.get(path)
        self.assertEqual(busy.status_code, 503)
        self.assertEqual(busy.headers.get("Retry-After"), "10")
        # The window per (link, address).
        trackshare._clear_limiters()
        old = trackshare._download_limiter.max_requests
        trackshare._download_limiter.max_requests = 1
        try:
            self.assertEqual(public.get(path).status_code, 200)
            third = public.get(path)
            self.assertEqual(third.status_code, 429)
            self.assertGreaterEqual(int(third.headers["Retry-After"]), 1)
            # A HEAD (the page's check) does not spend it.
            self.assertEqual(public.head(path).status_code, 200)
        finally:
            trackshare._download_limiter.max_requests = old
            trackshare._clear_limiters()
        TrackShare.update(expires=now() - timedelta(seconds=1)).where(
            TrackShare.id == link["id"]
        ).execute()
        self.assertEqual(public.get(path).status_code, 404)
        TrackShare.update(expires=None, revoked=now()).where(TrackShare.id == link["id"]).execute()
        self.assertEqual(public.get(path).status_code, 404)

    def test_the_admins_switch_turns_the_download_off(self):
        t = self._deezer_track("307")
        link = self._make_link(self.owner, t)
        path = f"/api/shared/track/{link['token']}/download"
        public = self._public()
        # An upgraded server: no Meta key, a config without the option — allowed.
        from neezer.db import Meta

        self.assertIsNone(Meta.get_or_none(Meta.key == "public_download"))
        self.assertEqual(public.head(path).status_code, 200)
        # Only an admin may turn it; a non-bool is refused.
        self.assertEqual(self.owner.post("/api/settings", json={"public_download": False}).status_code, 403)
        UserManager.add("root", "R00tt", admin=True)
        admin = self.app.test_client()
        admin.post("/api/login", json={"username": "root", "password": "R00tt"})
        self.assertTrue(admin.get("/api/settings").get_json()["public_download"])
        self.assertEqual(admin.post("/api/settings", json={"public_download": "no"}).status_code, 400)
        r = admin.post("/api/settings", json={"public_download": False})
        self.assertEqual(r.status_code, 200)
        self.assertFalse(r.get_json()["public_download"])
        self.assertEqual(Meta.get(Meta.key == "public_download").value, "0")
        # Off: no button on the page, and the route answers 403 at once.
        page = public.get(link["url"]).get_data(as_text=True)
        self.assertNotIn("id=dl", page)
        for method in (public.get, public.head):
            refused = method(path)
            self.assertEqual(refused.status_code, 403)
            self.assertEqual(refused.headers.get("Cache-Control"), "no-store")
        # Back on.
        admin.post("/api/settings", json={"public_download": True})
        self.assertIn("id=dl", public.get(link["url"]).get_data(as_text=True))
        self.assertEqual(public.head(path).status_code, 200)

    def test_the_config_file_sets_the_default_and_the_database_wins(self):
        t = self._deezer_track("308")
        link = self._make_link(self.owner, t)
        path = f"/api/shared/track/{link['token']}/download"
        self.app.config["WEBAPP"]["public_download"] = False
        self.assertEqual(self._public().head(path).status_code, 403)
        from neezer.webui.share import set_public_download

        with self.app.app_context():
            set_public_download(True)
        self.assertEqual(self._public().head(path).status_code, 200)

    def test_the_embed_offers_no_download(self):
        t = self._deezer_track("309")
        link = self._make_link(self.owner, t)
        page = self._public().get(link["url"] + "?embed=1").get_data(as_text=True)
        self.assertNotIn("id=dl", page)
        self.assertIn("target=_blank", page)  # its title opens the full page
