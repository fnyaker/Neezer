# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The equalizer presets of an account (neezer/webui/soundpresets.py, schema 20261226).

What may never go wrong: a preset is lost, comes back after its deletion, doubles
when two devices of the same person meet the account, or is seen by somebody else.
"""

import os
import tempfile
import unittest

from neezer import db as dbmod
from neezer.db import Meta, SoundPreset, User, init_database, release_database
from neezer.managers.user import UserManager
from neezer.webui import remote as R
from neezer.webui import soundpresets as P

from .test_cast import Endless, chunked
from .test_detach_a import _AppCase

FLAT = [0] * 10


def row(id="p1", name="Casque", at=1000, bands=None, **more):
    return {
        "id": id, "name": name, "at": at, "eq": True, "bands": bands or [6] + [0] * 9,
        "bass": 0.2, "gain": -3, "gainAuto": False, "norm": "medium", "normStep": "medium-high", **more,
    }


class SoundPresetsTestCase(_AppCase):
    def setUp(self):
        super().setUp()
        UserManager.add("bob", "B0bb")
        self.bob = self.app.test_client()
        rv = self.bob.post("/api/login", json={"username": "bob", "password": "B0bb"})
        self.assertEqual(rv.status_code, 200)

    def put(self, *rows, client=None, status=200):
        rv = (client or self.client).put("/api/sound/presets", json={"rows": list(rows)})
        self.assertEqual(rv.status_code, status, rv.get_json())
        return rv.get_json()

    def names(self, client=None):
        rv = (client or self.client).get("/api/sound/presets")
        self.assertEqual(rv.status_code, 200)
        return [p["name"] for p in rv.get_json()["presets"]]

    def test_a_preset_comes_back_as_it_was_sent_and_only_to_its_owner(self):
        sent = row(fav=True)
        answer = self.put(sent)
        self.assertEqual(answer["presets"], [sent])
        self.assertEqual(answer["refused"], [])
        self.assertEqual(self.client.get("/api/sound/presets").get_json()["presets"], [sent])
        self.assertEqual(self.names(self.bob), [])
        # The same id on another account is another preset.
        self.put(row(name="À Bob"), client=self.bob)
        self.assertEqual(self.names(), ["Casque"])
        self.assertEqual(self.app.test_client().get("/api/sound/presets").status_code, 401)

    def test_an_old_preset_keeps_saying_nothing_of_the_gain(self):
        old = row()
        for key in ("gain", "gainAuto", "normStep"):
            del old[key]
        back = self.put(old)["presets"][0]
        self.assertNotIn("gain", back)
        self.assertNotIn("gainAuto", back)
        self.assertEqual(back["normStep"], "")

    def test_the_last_write_wins_whatever_the_order_of_arrival(self):
        self.put(row(at=2000, name="Neuf"))
        self.assertEqual([p["name"] for p in self.put(row(at=1500, name="Vieux"))["presets"]], ["Neuf"])
        self.assertEqual([p["name"] for p in self.put(row(at=2500, name="Encore"))["presets"]], ["Encore"])
        # Repeated (an answer lost on the way): the same state.
        self.assertEqual([p["name"] for p in self.put(row(at=2500, name="Encore"))["presets"]], ["Encore"])

    def test_a_clock_ahead_does_not_win_for_ever(self):
        self.put(row(at=9e15, name="Du futur"))
        stored = self.client.get("/api/sound/presets").get_json()["presets"][0]
        self.assertLess(stored["at"], 9e14)
        self.assertEqual(self.put(row(at=9e15, name="Après"))["presets"][0]["name"], "Après")

    def test_a_deletion_is_not_undone_by_the_device_that_still_has_it(self):
        self.put(row(at=1000))
        self.assertEqual(self.put({"id": "p1", "at": 2000, "gone": True})["presets"], [])
        # The tablet left offline sends what it holds, older.
        self.assertEqual(self.put(row(at=1000))["presets"], [])
        # « Annuler », a later change: it is back.
        self.assertEqual(len(self.put(row(at=2001))["presets"]), 1)
        # A deletion that arrives before the preset it deletes.
        self.put({"id": "p9", "at": 5000, "gone": True})
        self.assertEqual(self.names(), ["Casque"])
        self.put(row(id="p9", at=4000, name="Trop tard"))
        self.assertEqual(self.names(), ["Casque"])

    def test_two_devices_meeting_the_account_double_nothing_and_lose_nothing(self):
        self.put(row(id="phone1"), row(id="phone2", name="Voiture"))
        self.put(
            row(id="web1", name="casque"),  # the same one, typed the same way
            row(id="web2", name="Voiture", bands=[1] * 10),  # another sound, same name
            row(id="web3", name="Nuit"),
        )
        self.assertEqual(self.names(), ["Casque", "Nuit", "Voiture", "Voiture 2"])
        # The same visit again changes nothing.
        self.put(row(id="web1", name="casque"), row(id="web2", name="Voiture", bands=[1] * 10))
        self.assertEqual(self.names(), ["Casque", "Nuit", "Voiture", "Voiture 2"])

    def test_values_are_clamped_and_bad_rows_ignored(self):
        answer = self.put(
            row(id="wild", name="  a\n\tb" + "x" * 90, bands=[99, -99, "x", None, True] + [1.23456] * 5, bass=7,
                gain=-400, norm="fort", normStep="?", fav="yes"),
            row(id="../../etc"), row(id=""), row(id=7), row(id="short", bands=[1]), "nothing", None, [],
            row(id="nan", at="hier"),
        )
        # JSON spells integers no float holds: they are no value, not a 500.
        huge = 10**400
        kept = self.put(row(id="huge", at=5000, bands=[huge] * 10, bass=-huge, gain=huge))
        self.assertEqual(kept["refused"], [])
        self.put(row(id="huge", at=-huge))
        # What it cannot hold is said, or the device would think it stored.
        self.assertEqual(answer["refused"], ["../../etc", "", "short"])
        rows = {p["id"]: p for p in self.client.get("/api/sound/presets").get_json()["presets"]}
        self.assertEqual(set(rows), {"wild", "nan", "huge"})
        self.assertEqual((rows["huge"]["bands"], rows["huge"]["bass"], rows["huge"]["gain"]), (FLAT, 0, 0))
        wild = rows["wild"]
        self.assertEqual(wild["bands"], [16, -16, 0, 0, 0] + [1.235] * 5)
        self.assertEqual((wild["bass"], wild["gain"], wild["norm"], wild["normStep"], wild["fav"]), (1, -20, "off", "", False))
        self.assertEqual(len(wild["name"]), P.MAX_NAME)
        self.assertTrue(wild["name"].startswith("a b"))
        for body in (None, [], {"rows": "x"}, {"rows": [{}] * (P.MAX_ROWS + 1)}):
            self.assertEqual(self.client.put("/api/sound/presets", json=body).status_code, 400)
        big = self.client.put("/api/sound/presets", data=b"{" + b" " * P.MAX_BODY, content_type="application/json")
        self.assertEqual(big.status_code, 413)
        # A chunked body says no length: it is read up to the limit and no further.
        body = Endless()
        rv = self.client.put("/api/sound/presets", content_type="application/json", **chunked(body))
        self.assertEqual(rv.status_code, 400)
        self.assertLessEqual(body.read_so_far, P.MAX_BODY)

    def test_the_account_is_bounded_and_says_what_it_refused(self):
        many = [row(id=f"p{i}", name=f"N{i}", bands=[i % 16] * 10) for i in range(P.MAX_PRESETS)]
        self.assertEqual(self.put(*many)["refused"], [])
        self.assertEqual(self.put(row(id="extra", name="De trop"))["refused"], ["extra"])
        self.assertEqual(len(self.names()), P.MAX_PRESETS)
        # Room again after a deletion, in the same request.
        self.assertEqual(
            self.put({"id": "p0", "at": 5000, "gone": True}, row(id="extra", name="De trop"))["refused"], [])
        # The deletions are bounded too.
        for start in (0, 300):
            self.put(*[{"id": f"g{i}", "at": 1000 + i, "gone": True} for i in range(start, start + 300)])
        with self.app.app_context():
            self.assertEqual(SoundPreset.select().where(SoundPreset.gone).count(), P.MAX_GONE)

    def test_a_remote_control_session_never_reaches_the_account(self):
        self.assertEqual(R.POLICY["sound_presets"], R.NEVER)
        self.assertEqual(R.POLICY["sound_presets_put"], R.NEVER)


class SoundPresetsUpgradeTestCase(unittest.TestCase):
    def test_a_server_from_before_gains_the_table_and_replays_it_harmlessly(self):
        with tempfile.TemporaryDirectory() as d:
            uri = "sqlite:///" + os.path.join(d, "old.db")
            init_database(uri)
            UserManager.add("alice", "Alic3", admin=True)
            dbmod.db.execute_sql("DROP TABLE sound_preset")
            Meta.update(value="20261220").where(Meta.key == "schema_version").execute()
            release_database()
            try:
                init_database(uri)
                self.assertEqual(Meta["schema_version"].value, dbmod.SCHEMA_VERSION)
                self.assertEqual(dbmod._missing_columns(), [])
                alice = User.get(User.name == "alice")
                SoundPreset.create(user=alice, id="p1", name="Casque", at=1, data="{}")
                dbmod.execute_sql_resource_script("schema/migration/sqlite/20261226.sql")
                self.assertEqual(SoundPreset.select().count(), 1)
                # Deleting the account takes its presets.
                alice.delete_instance(recursive=True)
                self.assertEqual(SoundPreset.select().count(), 0)
            finally:
                release_database()


if __name__ == "__main__":
    unittest.main()
