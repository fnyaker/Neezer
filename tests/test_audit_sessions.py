# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""What outlives a logout or an account (neezer/sessions.py, webui/party.py).

A session is a signed cookie. Clearing it in one browser left every copy of it
valid for a week; the only thing the server could do was end ALL the account's
sessions. Every test here replays a real copy of the cookie.
"""

import time

from neezer import sessions
from neezer.db import Meta, User
from neezer.managers.user import UserManager
from neezer.webui import party as P

from .test_audit_webui_modules import _TwoAccounts
from .test_deezer import count_statements

DEVICE = "device-of-this-phone"


class LogoutTestCase(_TwoAccounts):
    def login(self, name="bob", password="B0bb"):
        client = self.app.test_client()
        rv = client.post("/api/login", json={"username": name, "password": password})
        self.assertEqual(rv.status_code, 200)
        return client

    def copy(self, client):
        other = self.app.test_client()
        other.set_cookie("session", client.get_cookie("session").value)
        return other

    def alive(self, client):
        return client.get("/api/me").status_code == 200

    def older(self, client):
        """The cookie as a server from before the session ids signed it."""
        with client.session_transaction() as s:
            s.pop("sid", None)

    def test_a_copied_cookie_dies_with_the_logout_and_only_that_one(self):
        phone, laptop = self.login(), self.login()
        # Copied from the login answer itself, before any other request.
        thief = self.copy(phone)
        self.assertTrue(self.alive(thief))
        self.assertEqual(phone.post("/api/logout").status_code, 200)
        self.assertFalse(self.alive(thief))
        self.assertFalse(self.alive(phone))
        self.assertTrue(self.alive(laptop), "the other device stays signed in")
        phone.post("/api/login", json={"username": "bob", "password": "B0bb"})
        self.assertTrue(self.alive(phone), "and this one signs in again")

    def test_a_session_from_before_the_upgrade_survives_and_can_be_ended(self):
        client = self.login()
        client.post("/api/remote/here", json={"device": DEVICE})
        self.older(client)
        untouched = self.copy(client)  # copied before the upgrade
        self.assertTrue(self.alive(client))
        client.post("/api/logout")
        self.assertFalse(self.alive(untouched))

    def test_an_older_session_without_a_device_gets_an_id_on_its_first_request(self):
        client = self.login()
        self.older(client)
        self.assertTrue(self.alive(client))
        thief = self.copy(client)
        client.post("/api/logout")
        self.assertFalse(self.alive(thief))

    def test_the_check_costs_no_statement(self):
        client = self.login()
        with count_statements() as new:
            client.get("/api/favorites/pending")
        self.older(client)
        with count_statements() as old:
            client.get("/api/favorites/pending")
        self.assertEqual(new, old)

    def test_the_ended_ids_do_not_pile_up(self):
        Meta.create(key=sessions.PREFIX + "a" * 24, value=str(int(time.time()) - 1))
        for _ in range(2):
            self.login().post("/api/logout")
        self.login()  # signing in writes nothing
        keys = [m.key for m in Meta.select().where(Meta.key.startswith(sessions.PREFIX))]
        self.assertEqual(len(keys), 2)
        self.assertNotIn(sessions.PREFIX + "a" * 24, keys)

    def test_the_admin_pages_end_theirs_too(self):
        client = self.app.test_client()
        client.get("/user/login")
        with client.session_transaction() as s:
            token = s["_csrf_token"]
        client.post(
            "/user/login", data={"user": "alice", "password": "Alic3", "_csrf": token}
        )
        thief = self.copy(client)
        self.assertEqual(thief.get("/user/me").status_code, 200)
        with client.session_transaction() as s:
            token = s["_csrf_token"]
        client.post("/user/logout", data={"_csrf": token})
        self.assertEqual(thief.get("/user/me").status_code, 302)

    def test_a_lent_session_does_not_bring_back_an_ended_one(self):
        link = self.client.post(
            "/api/remote/links",
            json={"level": "read", "device": DEVICE, "device_name": "PC"},
        ).get_json()["link"]
        bob = self.login()
        bob.post("/api/remote/claim", json={"token": link["token"]})
        lent, lent_too = self.copy(bob), self.copy(bob)
        # Leaving gives bob's own session back, once, and ends the loan's copies.
        self.assertEqual(bob.post("/api/remote/leave").get_json()["restored"]["name"], "bob")
        self.assertTrue(self.alive(bob))
        self.assertFalse(self.alive(lent))
        self.assertIsNone(lent_too.post("/api/remote/leave").get_json()["restored"])

    def test_a_loan_open_elsewhere_does_not_outlive_the_logout_under_it(self):
        link = self.client.post(
            "/api/remote/links",
            json={"level": "read", "device": DEVICE, "device_name": "PC"},
        ).get_json()["link"]
        bob = self.login()
        thief = self.copy(bob)
        thief.post("/api/remote/claim", json={"token": link["token"]})
        bob.post("/api/logout")
        self.assertIsNone(thief.post("/api/remote/leave").get_json()["restored"])
        self.assertFalse(self.alive(thief))


class DeletedHostTestCase(_TwoAccounts):
    def tearDown(self):
        P._parties.clear()
        super().tearDown()

    def test_the_party_of_a_deleted_account_is_over(self):
        pid = self.bob_client.post("/api/party", json={}).get_json()["id"]
        guest = self.app.test_client()
        self.assertEqual(guest.get(f"/api/party/{pid}").status_code, 200)
        UserManager.delete_guarded(self.bob.id, User.get(User.name == "alice"))
        self.assertEqual(guest.get(f"/api/party/{pid}").status_code, 404)
