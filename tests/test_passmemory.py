# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A Subsonic password accepted once is not verified again for five minutes, and
nothing else changes. Verifications are COUNTED, on the real argon2."""

import subprocess
import sys
import threading
import unittest
from unittest import mock

from neezer.db import User
from neezer.managers import passmemory, user as managers_user
from neezer.managers.user import UserManager
from neezer.ratelimit import auth_limiter

from .testbase import TestBase


class PassMemoryTestCase(TestBase):
    __with_api__ = True
    __with_webui__ = True

    def setUp(self):
        super().setUp()
        passmemory.memory._forget()
        self.verified = []
        real = managers_user._hasher

        class Counting:
            def __getattr__(_self, name):
                return getattr(real, name)

            def verify(_self, stored, password):
                self.verified.append(password)
                return real.verify(stored, password)

        patcher = mock.patch.object(managers_user, "_hasher", Counting())
        patcher.start()
        self.addCleanup(patcher.stop)

    def _ping(self, password="B0b", name="bob", **more):
        r = self.client.get("/rest/ping", query_string={"u": name, "p": password, "c": "t", "f": "json", **more})
        return r.get_json()["subsonic-response"]["status"] == "ok"

    def _set_hash_elsewhere(self, password):
        """What another worker does: the row changes, this process hears nothing."""
        User.update(password=managers_user._hasher.hash(password)).where(User.name == "bob").execute()

    def test_one_verification_for_many_requests(self):
        self.assertEqual([self._ping() for _ in range(5)], [True] * 5)
        self.assertTrue(self._ping("enc:" + b"B0b".hex()))
        self.assertEqual(self.verified, ["B0b"])

    def test_a_changed_password_is_refused_at_once(self):
        self._ping()
        UserManager.change_password2("bob", "Other-pass-1")
        self.assertEqual((self._ping(), self._ping("Other-pass-1")), (False, True))
        self._set_hash_elsewhere("Third-pass-1")
        self.assertEqual((self._ping("Other-pass-1"), self._ping("Third-pass-1")), (False, True))
        # The same password hashed again is another stored hash.
        self.verified.clear()
        self._set_hash_elsewhere("Third-pass-1")
        self.assertTrue(self._ping("Third-pass-1"))
        self.assertEqual(self.verified, ["Third-pass-1"])

    def test_a_refusal_is_verified_every_time_and_never_kept(self):
        self._ping()
        self.verified.clear()
        self.assertEqual([self._ping("wrong") for _ in range(3)], [False] * 3)
        self.assertEqual(self.verified, ["wrong"] * 3)
        self.assertEqual(len(passmemory.memory._until), 1)

    def test_the_time_runs_from_the_verification(self):
        with mock.patch.object(passmemory.time, "monotonic") as clock:
            for at, count in ((0, 1), (200, 1), (299, 1), (300, 2), (599, 2), (600, 3)):
                clock.return_value = at
                self.assertTrue(self._ping())
                self.assertEqual(len(self.verified), count, at)

    def test_a_disabled_or_deleted_account_is_refused_at_once(self):
        self._ping()
        User.update(disabled=True).where(User.name == "bob").execute()
        self.verified.clear()
        self.assertFalse(self._ping())
        # As slow as a wrong password: the refusal does not say it was right.
        self.assertEqual(self.verified, ["B0b"])
        User.update(disabled=False).where(User.name == "bob").execute()
        UserManager.delete_by_name("bob")
        self.assertFalse(self._ping())

    def test_rights_are_read_on_each_request(self):
        def users():
            r = self.client.get("/rest/getUsers", query_string={"u": "alice", "p": "Alic3", "c": "t", "f": "json"})
            return r.get_json()["subsonic-response"]["status"]

        self.assertEqual(users(), "ok")
        User.update(admin=False).where(User.name == "alice").execute()
        self.assertEqual(users(), "failed")

    def test_the_same_password_is_not_another_account_s(self):
        UserManager.change_password2("alice", "Same-pass-1")
        User.update(password=User.get(User.name == "alice").password).where(User.name == "bob").execute()
        self.assertTrue(self._ping("Same-pass-1", "alice"))
        self.verified.clear()
        self.assertTrue(self._ping("Same-pass-1", "bob"))
        self.assertEqual(len(self.verified), 1)

    def test_the_other_doors_always_verify(self):
        self._ping()
        self.verified.clear()
        for _ in range(2):
            r = self.client.post("/api/login", json={"username": "bob", "password": "B0b"})
            self.assertEqual(r.status_code, 200)
            self.client.get("/rest/ping?c=t", auth=("bob", "B0b"))
        with self.assertRaises(ValueError):
            UserManager.change_password(User.get(User.name == "bob").id, "wrong", "Other-pass-1")
        self.assertEqual(self.verified, ["B0b"] * 4 + ["wrong"])

    def test_failures_still_count_and_block(self):
        for key in ("127.0.0.1", auth_limiter.user_key("bob")):
            auth_limiter.reset(key)
            self.addCleanup(auth_limiter.reset, key)
        self.assertTrue(self._ping())
        app = self.client.application
        app.testing = False
        try:
            tries = 0
            while not auth_limiter.is_blocked_any("127.0.0.1", "bob"):
                self._ping("wrong")
                tries += 1
                self.assertLess(tries, 100)
            before = len(self.verified)
            self.assertFalse(self._ping())  # remembered, and blocked all the same
            self.assertEqual(len(self.verified), before)
        finally:
            app.testing = True

    def test_nothing_readable_is_kept(self):
        self._ping()
        stored = User.get(User.name == "bob").password
        kept = repr(vars(passmemory.memory)) + repr(passmemory.memory)
        for secret in ("B0b", stored):
            self.assertNotIn(secret, kept)


class AcceptsTestCase(unittest.TestCase):
    def setUp(self):
        self.memory = passmemory.PassMemory()

    def test_fields_never_run_into_each_other(self):
        self.assertTrue(self.memory.accepts("u", "ab", "c", lambda: True))
        self.assertFalse(self.memory.accepts("u", "a", "bc", lambda: False))
        self.assertFalse(self.memory.accepts("ua", "b", "c", lambda: False))

    def _together(self, answer):
        """Eight requests with one password, all there before the first ends."""
        calls, said, gate = [], [], threading.Event()
        waiting = threading.Semaphore(0)

        class Told(threading.Event):
            def wait(self, timeout=None):
                waiting.release()
                return super().wait(timeout)

        def verify():
            calls.append(1)
            if len(calls) == 1:
                gate.wait(10)
            return answer

        with mock.patch.object(passmemory.threading, "Event", Told):
            threads = [
                threading.Thread(target=lambda: said.append(self.memory.accepts("u", "h", "p", verify)))
                for _ in range(8)
            ]
            for t in threads:
                t.start()
            for _ in range(7):
                self.assertTrue(waiting.acquire(timeout=10))
            gate.set()
            for t in threads:
                t.join(10)
        self.assertEqual((said, self.memory._checking), ([answer] * 8, {}))
        return len(calls)

    def test_one_verifies_and_the_others_wait(self):
        self.assertEqual(self._together(True), 1)

    def test_a_refusal_is_not_shared(self):
        self.assertEqual(self._together(False), 8)
        self.assertEqual(len(self.memory._until), 0)

    def test_a_verification_that_breaks_leaves_nobody_waiting(self):
        with self.assertRaises(ZeroDivisionError):
            self.memory.accepts("u", "h", "p", lambda: 1 / 0)
        self.assertEqual((self.memory._checking, len(self.memory._until)), ({}, 0))

    def test_it_stays_small_and_drops_the_least_used(self):
        for n in range(passmemory.MOST):
            self.memory.accepts(str(n), "h", "p", lambda: True)
        self.memory.accepts("0", "h", "p", lambda: False)  # used
        self.memory.accepts("new", "h", "p", lambda: True)
        self.assertEqual(len(self.memory._until), passmemory.MOST)
        self.assertTrue(self.memory.accepts("0", "h", "p", lambda: False))
        self.assertFalse(self.memory.accepts("1", "h", "p", lambda: False))

    def test_a_fork_has_its_own_key_and_nothing_kept(self):
        code = (
            "import os\n"
            "from neezer.managers.passmemory import memory as m\n"
            "m.accepts('u', 'h', 'p', lambda: True)\n"
            "m._lock.acquire()\n"  # held by a thread the child does not have
            "key, (r, w) = m._key, os.pipe()\n"
            "if os.fork() == 0:\n"
            "    os.write(w, b'%d%d' % (m._key != key, m.accepts('u', 'h', 'p', lambda: False)))\n"
            "    os._exit(0)\n"
            "os.wait()\n"
            "print(os.read(r, 9).decode())\n"
        )
        done = subprocess.run([sys.executable, "-c", code], capture_output=True, text=True, timeout=60)
        self.assertEqual(done.stdout.strip(), "10", done.stderr)


if __name__ == "__main__":
    unittest.main()
