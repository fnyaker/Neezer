# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Two processes creating the same server secret on a first boot.

Both miss the row, both generate a key; the second insert is refused by the
primary key. That process used to die at startup on the IntegrityError instead
of using the key the first one stored — and the two must share ONE key.
"""

from base64 import b64decode, b64encode

from neezer import utils
from neezer.db import Meta

from .test_lan_crypto import LanDatabaseCase


class SecretKeyRaceTestCase(LanDatabaseCase):
    NAME = "audit_secret"

    def setUp(self):
        super().setUp()
        cache = utils.__dict__["__key_cache"]
        cache.pop(self.NAME, None)
        self.addCleanup(cache.pop, self.NAME, None)

    def test_the_loser_of_the_race_uses_the_winners_key(self):
        winner = b"w" * 128
        real_get = Meta.get_by_id.__func__
        state = {"raced": False}

        def get_by_id(cls, pk):
            try:
                return real_get(cls, pk)
            except Meta.DoesNotExist:
                if not state["raced"]:
                    # The other process stores its key right after our read.
                    state["raced"] = True
                    Meta.create(key=pk, value=b64encode(winner).decode())
                raise

        Meta.get_by_id = classmethod(get_by_id)
        try:
            key = utils.get_secret_key(self.NAME)
        finally:
            del Meta.get_by_id
        self.assertTrue(state["raced"])
        self.assertEqual(key, winner)
        self.assertEqual(b64decode(Meta[self.NAME].value), winner)
        self.assertEqual(Meta.select().where(Meta.key == self.NAME).count(), 1)

    def test_a_first_boot_alone_still_creates_and_keeps_its_key(self):
        key = utils.get_secret_key(self.NAME)
        self.assertEqual(len(key), 128)
        utils.__dict__["__key_cache"].pop(self.NAME)
        self.assertEqual(utils.get_secret_key(self.NAME), key)


if __name__ == "__main__":
    import unittest

    unittest.main()
