# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The YouTube Music session linked for the export becomes ONE import account,
however many requests arrive at once.

``GET /me/accounts`` adopts a pre-accounts YouTube link on its first read after
an upgrade (``my_accounts`` → ``link_youtube``), and the SPA reads that route
from several screens. The check (no row) and the create were two statements
with nothing between them, so two reads in the same instant both saw no row
and both made one: two « YouTube Music » accounts, each importing the same
library (audit webcomp03, 2026-12). The server runs one process with threads
(docker/gunicorn.conf.py), so a process lock closes the gap.
"""

import threading
from unittest import mock

from neezer.db import ProviderAccount, User
from neezer.webui import myaccounts

from .test_detach_a import _AppCase


class ConcurrentAdoptionTestCase(_AppCase):
    def test_two_simultaneous_links_make_one_row(self):
        me = User.get(User.name == "alice")
        barrier = threading.Barrier(2, timeout=1.0)
        real = ProviderAccount.get_or_none

        def racy(*args, **kwargs):
            # Hold each caller between its check and its create until the other
            # has checked too: the interleaving two threads can hit by chance.
            row = real(*args, **kwargs)
            try:
                barrier.wait()
            except threading.BrokenBarrierError:
                pass
            return row

        errors = []

        def link():
            try:
                with self.app.app_context():
                    myaccounts.link_youtube(me.id, "YT")
            except Exception as exc:  # pragma: no cover - reported below
                errors.append(exc)

        with mock.patch.object(ProviderAccount, "get_or_none", side_effect=racy):
            threads = [threading.Thread(target=link) for _ in range(2)]
            for t in threads:
                t.start()
            for t in threads:
                t.join(10)
        self.assertEqual(errors, [])
        rows = ProviderAccount.select().where(
            (ProviderAccount.provider == "youtube") & (ProviderAccount.user == me.id)
        ).count()
        self.assertEqual(rows, 1)
