# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The registry reads its order and its switches in ONE statement.

``Registry._settings`` is refreshed every second under load ("read for every
provider on every search") and issued one ``SELECT`` for the order plus one
per registered provider: 4 statements for 3 providers, 1 now, same values.
"""

import logging
import unittest

from neezer import db
from neezer.providers.fake import FakeProvider
from neezer.providers.registry import MemoryStore, MetaStore, Registry


class _Selects(logging.Handler):
    def __init__(self):
        super().__init__(logging.DEBUG)
        self.seen = []

    def emit(self, record):
        sql = str(record.msg[0] if isinstance(record.msg, tuple) else record.msg)
        if sql.lstrip().upper().startswith("SELECT"):
            self.seen.append(sql)


class SettingsReadTestCase(unittest.TestCase):
    def setUp(self):
        db.init_database("sqlite:")
        self.addCleanup(db.release_database)
        self.registry = Registry(store=MetaStore())
        for pid in ("one", "two", "three"):
            self.registry.register(FakeProvider(id=pid))

    def _read(self):
        self.registry._cache = None
        handler = _Selects()
        log = logging.getLogger("peewee")
        level = log.level
        log.addHandler(handler)
        log.setLevel(logging.DEBUG)
        try:
            return self.registry._settings(), handler.seen
        finally:
            log.removeHandler(handler)
            log.setLevel(level)

    def test_one_statement_whatever_the_number_of_providers(self):
        _, statements = self._read()
        self.assertEqual(len(statements), 1, statements)

    def test_the_values_are_the_ones_stored(self):
        self.registry.set_order(["two", "one", "three"])
        self.registry.set_enabled("three", False)
        self.registry.set_enabled("one", True)
        (order, flags), _ = self._read()
        self.assertEqual(order, ["two", "one", "three"])
        self.assertEqual(flags, {"one": True, "two": None, "three": False})
        self.assertFalse(self.registry.is_enabled("three"))

    def test_the_memory_store_answers_the_same(self):
        store = MemoryStore()
        store.set("prov.order", "b,a")
        store.set("prov.a.on", "0")
        self.assertEqual(
            store.get_many(["prov.order", "prov.a.on", "prov.b.on"]),
            {"prov.order": "b,a", "prov.a.on": "0"},
        )

    def test_a_store_without_get_many_still_works(self):
        class Old:
            def __init__(self):
                self.values = {"prov.order": "x,y", "prov.x.on": "0"}

            def get(self, key):
                return self.values.get(key)

            def set(self, key, value):
                self.values[key] = value

        registry = Registry(store=Old())
        for pid in ("x", "y"):
            registry.register(FakeProvider(id=pid))
        order, flags = registry._settings()
        self.assertEqual(order, ["x", "y"])
        self.assertEqual(flags, {"x": False, "y": None})


if __name__ == "__main__":
    unittest.main()
