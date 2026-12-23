"""A whole source, in one file: a shop of three whistles (tests/test_toy_source.py)."""

import math
import struct
import wave

from neezer.providers.base import AUDIO, SEARCH, Provider

SHOP = {"la": ("Le la", 440), "mi": ("Le mi", 659), "do": ("Le do", 523)}


class Sifflet(Provider):
    id = "sifflet"
    name = "Sifflet"
    capabilities = frozenset({SEARCH, AUDIO})

    def search(self, query, kinds=("track",), limit=20):
        found = [r for r, (title, _hz) in SHOP.items() if query.lower() in f"{title} siffleur".lower()]
        return {"tracks": [
            {"ref": r, "title": SHOP[r][0], "duration": 2, "artists": [{"name": "Siffleur"}]} for r in found[:limit]]}

    def offers(self, ref):
        return [{"fmt": "wav", "bitrate": 1411, "lossless": True}]

    def fetch(self, ref, offer, dest):
        with wave.open(str(dest), "wb") as out:
            out.setparams((2, 2, 44100, 0, "NONE", ""))
            for i in range(2 * 44100):
                out.writeframesraw(struct.pack("<h", int(9000 * math.sin(math.tau * SHOP[ref][1] * i / 44100))) * 2)
