# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Every format the upload accepts is heard: the file itself by a client that
reads it, Opus by the others (``webui/readable.py``). Real files, real ffmpeg."""

import io
import os
import shutil
import struct
import subprocess
import unittest

from neezer.db import Track
from neezer.deezer import local
from neezer.webui import readable

from .test_archiver import ServerCase

#: What the native apps say (``nz_api::READS``).
NATIVE = {readable.HEADER: "aiff, alac"}
OPUS = b"OggS"



def in_a_file(tmp, ext, *args):
    path = os.path.join(tmp, "made." + ext)  # a muxer that has to seek
    subprocess.run(
        ["ffmpeg", "-v", "error", "-nostdin", "-f", "lavfi", "-i", "sine=frequency=440:duration=3:sample_rate=44100",
         "-ac", "2", *args, "-y", path], check=True)
    with open(path, "rb") as fh:
        return fh.read()


def dsf(seconds=1, rate=2822400):
    """A DSD64 file; ffmpeg reads the format and writes none."""
    blocks = -(-seconds * rate // 8 // 4096)
    audio = bytes([0x69]) * (blocks * 4096 * 2)
    fmt = struct.pack("<4sQIIIIIIQII", b"fmt ", 52, 1, 0, 2, 2, rate, 1, seconds * rate, 4096, 0)
    data = struct.pack("<4sQ", b"data", 12 + len(audio)) + audio
    return struct.pack("<4sQQQ", b"DSD ", 28, 28 + len(fmt) + len(data), 0) + fmt + data


@unittest.skipUnless(shutil.which("ffmpeg"), "needs ffmpeg")
class UploadFormats(ServerCase):
    def files(self):
        tmp = os.path.dirname(self.archive)
        mp4 = ("-f", "ipod")
        return {
            "flac": in_a_file(tmp, "flac"), "mp3": in_a_file(tmp, "mp3", "-b:a", "320k"),
            "ogg": in_a_file(tmp, "ogg", "-c:a", "libvorbis"), "oga": in_a_file(tmp, "oga", "-c:a", "libvorbis"),
            "opus": in_a_file(tmp, "opus", "-c:a", "libopus"),
            "m4a": in_a_file(tmp, "m4a", "-c:a", "aac"), "mp4": in_a_file(tmp, "mp4", "-c:a", "aac"),
            "alac": in_a_file(tmp, "alac", "-c:a", "alac", *mp4), "aac": in_a_file(tmp, "aac", "-c:a", "aac"),
            "wav": in_a_file(tmp, "wav"), "aif": in_a_file(tmp, "aif"), "aiff": in_a_file(tmp, "aiff"),
            "aifc": in_a_file(tmp, "aifc", "-c:a", "pcm_s16be", "-f", "aiff"),
            "wma": in_a_file(tmp, "wma", "-c:a", "wmav2", "-b:a", "128k"), "wv": in_a_file(tmp, "wv", "-c:a", "wavpack"),
            "dsf": dsf(),
        }

    def upload(self, name, data):
        said = self.client.post(
            "/api/upload", data={"files": (io.BytesIO(data), name)}, content_type="multipart/form-data").get_json()
        return said["imported"][0]["id"] if said["imported"] else None

    def test_each_one(self):
        files = self.files()
        # Nothing here writes Monkey's Audio nor Musepack; both follow the rule of « wma ».
        self.assertEqual(local.AUDIO_EXTS - set(files), {"ape", "mpc"})
        files["en alac.m4a"] = files["alac"]
        seen = {}
        for ext, data in files.items():
            name = ext if "." in ext else "titre." + ext
            tid = self.upload(name, data)
            if tid is None:
                seen[ext] = "refused"
                continue

            def ask(query="", tid=tid, **kw):
                r = self.client.get(f"/api/stream/{tid}{query}", **kw)
                self.assertEqual(r.status_code, 200, (ext, query))
                return r.data

            browser, native = ask(), ask(headers=NATIVE)
            for got in (browser, native):
                self.assertTrue(got == data or got[:4] == OPUS, ext)
            seen[ext] = ("file" if browser == data else "opus", "file" if native == data else "opus")
            # A rung is Opus, or a small file the client reads: never the WMA itself.
            low = ask("?q=OPUS_320")
            self.assertTrue(low[:4] == OPUS or (low == data and seen[ext][0] == "file"), ext)
            # The player's question has the same answer as the stream.
            ready = self.client.get(f"/api/stream/{tid}/ready").get_json()
            self.assertTrue(ready["ready"] and ready["offset"] | (seen[ext][0] == "file"), (ext, ready))
            if seen[ext][0] == "opus":
                self.assertEqual(ask("?start=1.0")[:4], OPUS, ext)
        both, nobody, ours = ("file", "file"), ("opus", "opus"), ("opus", "file")
        self.assertEqual(seen, {
            **dict.fromkeys(("flac", "mp3", "ogg", "oga", "opus", "m4a", "mp4", "aac", "wav"), both),
            **dict.fromkeys(("aif", "aiff", "aifc", "alac", "en alac.m4a"), ours),
            **dict.fromkeys(("wma", "wv", "dsf"), nobody),
        })
        self.assertEqual(Track.select().count(), len(files))

    def test_a_bare_aac_stream(self):
        """No tag: its file name; an ID3 tag in front: that. Its length is counted."""
        from mutagen.id3 import ID3, TIT2, TPE1

        tmp = os.path.dirname(self.archive)
        data = in_a_file(tmp, "aac", "-c:a", "aac")
        tid = self.upload("Mon titre.aac", data)
        bare = Track.get_by_id(tid)
        self.assertEqual((bare.title, bare.artist.name, bare.duration), ("Mon titre", "[unknown]", 3))
        tags = ID3()
        tags.add(TIT2(encoding=3, text="Le vrai titre"))
        tags.add(TPE1(encoding=3, text="Moi"))
        tagged = os.path.join(tmp, "tagged.aac")
        with open(tagged, "wb") as fh:
            fh.write(data)
        tags.save(tagged)
        with open(tagged, "rb") as fh:
            row = Track.get_by_id(self.upload("x.aac", fh.read()))
        self.assertEqual((row.title, row.artist.name, row.duration), ("Le vrai titre", "Moi", 3))
        # A name is not enough, nor a stream that is cut in its first frame.
        self.assertIsNone(self.upload("faux.aac", b"ceci n'est pas du son" * 100))
        self.assertIsNone(self.upload("court.aac", data[:40]))
        self.assertIsNone(self.upload("vide.aac", b""))

    def test_the_page_of_a_shared_list(self):
        """It asks for the original when its link carries it; a scanned file is
        shown there (a person's upload is not), whatever its format."""
        tmp = os.path.dirname(self.archive)
        said = {
            self.upload("a.wma", in_a_file(tmp, "wma", "-c:a", "wmav2")): OPUS,
            self.upload("b.wav", in_a_file(tmp, "wav")): b"RIFF",
        }
        Track.update(owner=None).execute()
        pl = self.client.post("/api/playlists", json={"title": "L", "tracks": list(said)}).get_json()["id"]
        token = self.client.post(f"/api/playlist/{pl}/share", json={}).get_json()["link"]["token"]
        for tid, magic in said.items():
            for query in ("", "?q=FLAC"):
                r = self.client.get(f"/api/shared/playlist/{token}/stream/{tid}{query}")
                self.assertEqual((r.status_code, r.data[:4]), (200, magic), query)


if __name__ == "__main__":
    unittest.main()
