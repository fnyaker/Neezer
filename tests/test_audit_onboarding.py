# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Audit: an onboarding failure is retried when the client was told to come
back, a stale pool is rebuilt, and portraits are fetched a few at a time and
not again once refused."""

import threading
import time
from datetime import timedelta
from unittest import mock

from neezer.db import now
from neezer.deezer import onboarding_pool as pool

from . import test_onboarding as _to

WAIT = 10.0


class _Clock:
    """``pool``'s own clock, moved by hand."""

    def __init__(self):
        self.offset = 0.0

    def __getattr__(self, name):
        return getattr(time, name)

    def monotonic(self):
        return time.monotonic() + self.offset


class AuditOnboardingTestCase(_to.OnboardingTestCase):
    def setUp(self):
        super().setUp()
        self.clock = _Clock()
        p = mock.patch.object(pool, "time", self.clock)
        p.start()
        self.addCleanup(p.stop)

    # -- related artists -------------------------------------------------

    def test_a_failed_related_lookup_is_retried_after_the_delay(self):
        card = _to.deezer_card(5, "Five")
        self.fake.fail = True
        with self.app.app_context():
            pool._run_related(self.app, "5")
            first = pool.similar_payload(self.app, self.alice, card)
            self.assertEqual((first["state"], first["error"]), ("error", "deezer-unreachable"))
            wait = first["retry_after"]
            # Asked again at once: still the error, and Deezer is not hammered.
            again = pool.similar_payload(self.app, self.alice, card)
            self.assertEqual(again["state"], "error")
            self.assertNotIn("until", pool.related_state(self.app, "5"))
            # The client comes back when it was told to; Deezer answers now.
            self.fake.fail = False
            self.clock.offset += wait + 1
            later = pool.similar_payload(self.app, self.alice, card)
            self.assertEqual(later["state"], "pending", "the stored error outlived its retry_after")
            self.assertIn(("deezer", "5"), pool._related_queued)
            pool._run_related(self.app, "5")
            ready = pool.similar_payload(self.app, self.alice, card)
            self.assertEqual(ready["state"], "ready")

    # -- the pool ---------------------------------------------------------

    def test_a_stale_pool_is_rebuilt_without_a_restart(self):
        started = []
        p = mock.patch.object(pool, "_worker", lambda app, kind: started.append(kind))
        p.start()
        self.addCleanup(p.stop)
        cards = [_to.deezer_card(i, f"Artist {i}") for i in range(1, 40)]
        with self.app.app_context():
            # Built at boot, three weeks ago by now.
            self._install(cards, built_at=now() - timedelta(days=21))
            self.assertFalse(pool._fresh(pool.get_pool(self.app, "deezer")))
            # Just attempted: not retried on every request.
            self.assertFalse(pool.ensure_build(self.app, "deezer"))
            self.clock.offset += pool.REBUILD_RETRY_S + 1
            self.assertTrue(
                pool.ensure_build(self.app, "deezer"),
                "a pool past its 24 h was never rebuilt while the process lived",
            )
        deadline = time.monotonic() + WAIT
        while not started and time.monotonic() < deadline:
            time.sleep(0.01)
        self.assertEqual(started, ["deezer"])

    # -- portraits ----------------------------------------------------------

    def _youtube_cards(self, n):
        cards = [_to.youtube_card(f"UC{i:022d}", f"Channel {i}") for i in range(n)]
        self._install(cards, kind="youtube")
        return cards

    def test_portraits_are_fetched_a_few_at_a_time(self):
        gate = threading.Event()
        lock = threading.Lock()
        state = {"now": 0, "peak": 0, "done": 0}

        def picture(app, entity_id, size=250, fetch=True):
            with lock:
                state["now"] += 1
                state["peak"] = max(state["peak"], state["now"])
            gate.wait(WAIT)
            with lock:
                state["now"] -= 1
                state["done"] += 1

        p = mock.patch.object(pool, "picture", picture)
        p.start()
        self.addCleanup(p.stop)
        with self.app.app_context():
            cards = self._youtube_cards(12)
            for card in cards:
                self.assertTrue(pool.request_picture(self.app, card.entity_id))
            time.sleep(0.3)
            with lock:
                peak = state["peak"]
            gate.set()
            deadline = time.monotonic() + WAIT
            while state["done"] < 12 and time.monotonic() < deadline:
                time.sleep(0.01)
        self.assertEqual(state["done"], 12)
        self.assertLessEqual(peak, pool.PICTURE_SLOTS, "one connection per portrait")

    def test_a_refused_portrait_is_not_fetched_again(self):
        asked = []

        class Refused:
            status_code = 404
            headers = {}

            def __enter__(self):
                return self

            def __exit__(self, *exc):
                return False

        def get(url, **kw):
            asked.append(url)
            return Refused()

        with self.app.app_context():
            card = self._youtube_cards(1)[0]
            with mock.patch.object(pool.requests, "get", get), mock.patch.object(
                pool, "youtube_status", lambda user=None: {"error": None}
            ):
                self.assertIsNone(pool.picture(self.app, card.entity_id))
                self.assertIsNone(pool.picture(self.app, card.entity_id))
                self.assertIsNone(pool.picture(self.app, card.entity_id))
        self.assertEqual(len(asked), 1, "a portrait that answered 404 was fetched on every view")


# Only the tests above run here: the inherited ones already ran in test_onboarding.
for _name in dir(_to.OnboardingTestCase):
    if _name.startswith("test_"):
        setattr(AuditOnboardingTestCase, _name, None)
del _name
