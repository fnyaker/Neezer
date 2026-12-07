# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A listen party fetches from Deezer only what its host may stream.

A Deezer id published by the host was accepted as is, and a guest's chunk
request then queued its download on the server's account at the priority of
somebody waiting — for a host the admin had refused the ``stream`` feature,
whom ``/api/stream`` answers ``deezer-denied``.
"""

from neezer import access
from neezer.db import ProviderGrant, User
from neezer.webui import party as P

from . import test_party as _tp


class PartyGrantTestCase(_tp.PartyTestCase):
    def setUp(self):
        super().setUp()
        # A server WITH a Deezer account, lent to its admin only.
        from neezer.deezer.provider import DeezerProvider

        from .test_webui import MockDz

        provider = DeezerProvider("arl", self.archive, "FLAC")
        provider._dz = MockDz()
        self.app.deezer = provider
        alice = User.get(User.name == "alice")
        ProviderGrant.delete().execute()
        row = access.ensure_server_account(owner=alice)
        access.set_grants("deezer", str(row.id), "*", [f"u:{alice.id}"])
        access.invalidate()
        self.addCleanup(access.invalidate)
        self.bob = self.app.test_client()
        self.bob.post("/api/login", json={"username": "bob", "password": "B0bbb"})

    def _party(self, client):
        pid = client.post("/api/party", json={}).get_json()["id"]
        rv = client.post(
            f"/api/party/{pid}/state",
            json={"track": {"id": "3135556", "title": "T"}, "t": P.server_ms(), "p": 0},
        )
        self.assertEqual(rv.status_code, 200, rv.get_json())
        P._parties[pid].media["3135556"]["since"] -= P.ARCHIVE_GRACE + 1
        return pid

    def test_a_host_refused_deezer_makes_the_server_fetch_nothing(self):
        self.assertFalse(access.can(User.get(User.name == "bob"), "deezer", "stream"))
        pid = self._party(self.bob)
        for k in (0, 1, 2):
            rv = self.guest.get(f"/api/party/{pid}/chunk/3135556/{k}")
            # Nothing will bring it: not "preparing" for ever.
            self.assertEqual(rv.status_code, 404)
        self.assertEqual(self.app.deezer_prefetch.ids, [])

    def test_a_host_who_may_stream_still_gets_it_fetched_once(self):
        pid = self._party(self.host)
        for k in (0, 1):
            self.assertEqual(self.guest.get(f"/api/party/{pid}/chunk/3135556/{k}").status_code, 503)
        self.assertEqual(self.app.deezer_prefetch.ids, ["3135556"])


for _name in dir(_tp.PartyTestCase):
    if _name.startswith("test"):
        setattr(PartyGrantTestCase, _name, None)
