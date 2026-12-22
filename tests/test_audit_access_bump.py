# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Rights are cached (``access.snapshot``): every write that changes them has to
say so, or it applies at the next restart. Each case reads the rights before the
write, as a running server has, and from a second process too, which only sees
the version kept in ``Meta``."""

from unittest import mock

from neezer import access, libraryimport
from neezer.db import ProviderAccount, now
from neezer.managers.user import UserManager

from .test_access import _Case


class RightsAreReadAgainTestCase(_Case):
    CLOSE_ANONYMOUS = False

    def may(self, user):
        """What the cached rights say."""
        self.due()
        return access.snapshot().serving(str(user.id), "deezer", "stream")

    @staticmethod
    def due():
        """``snapshot`` looks at the version every few seconds at most: no clock
        here, the cached state is made old."""
        if access._state is not None:
            access._state = (float("-inf"), *access._state[1:])

    def seen_elsewhere(self, write):
        """The same write, seen by a process that did not make it: only the
        version tells it."""
        with mock.patch.object(access, "invalidate"):
            write()

    def test_a_person_enabled_again_has_their_accounts(self):
        self.as_alice()
        self.server_account()
        self.grant("*", ["all"])
        before = self.may(self.bob)
        self.assertTrue(before)
        for run in (lambda write: write(), self.seen_elsewhere):
            run(lambda: UserManager.update_guarded(self.bob.id, self.alice, disabled=True))
            self.assertEqual(self.may(self.bob), [])
            run(lambda: UserManager.update_guarded(self.bob.id, self.alice, disabled=False))
            self.assertEqual(self.may(self.bob), before)

    def _own_account(self, status):
        row = ProviderAccount.create(
            provider="deezer", user=self.bob, mode="arl", secret="x", options="{}", status=status, created=now(),
        )
        access.bump()
        return row

    def test_an_import_that_finds_the_account_refused_or_well_again(self):
        self.as_alice()
        self.server_account()
        row = self._own_account("ok")
        self.assertIn(str(row.id), self.may(self.bob))
        with mock.patch.object(libraryimport, "source_for", side_effect=libraryimport.ProviderAuth("no")):
            libraryimport.run(self.app, row.id)
        self.assertNotIn(str(row.id), self.may(self.bob))
        with mock.patch.object(libraryimport, "source_for", return_value=mock.Mock()):
            libraryimport.run(self.app, row.id, kinds=())
        self.assertEqual(ProviderAccount.get_by_id(row.id).status, "ok")
        self.assertIn(str(row.id), self.may(self.bob))
