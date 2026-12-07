# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The account import under the cases an audit found it wrong in: an item
ticked while a run is in flight, an account unlinked during its run, the daily
watcher's accounts all due together, and a YouTube artist whose name starts
with an accented capital."""

import threading
from unittest import mock

from neezer import libraryimport as li
from neezer.db import Artist, LibraryItem, ProviderAccount, StarredArtist
from neezer.deezer import ids

from .test_library_import import _ImportCase


class _Source:
    """A provider's library with ``count`` loved tracks."""

    def __init__(self, count, during=None):
        self.items = [{"ref": str(n), "title": f"T{n}"} for n in range(count)]
        self.applied = []
        self.during = during

    def listing(self, kind):
        return list(self.items)

    def apply(self, kind, batch, user):
        self.applied.append((kind, [i["ref"] for i in batch]))
        if self.during is not None:
            self.during()
        return len(batch)


class _AccountCase(_ImportCase):
    def account(self, user=None):
        return ProviderAccount.create(
            provider="deezer", user=user or self.bob, label="dz", mode="arl", status="ok"
        )


class TickedDuringARunTestCase(_AccountCase):
    def test_an_item_ticked_while_a_run_is_in_flight_is_imported_by_that_run(self):
        row = self.account()
        album = {"ref": "42", "title": "Album"}
        other = {"ref": "43", "title": "Autre"}
        calls = []

        def run(app, account_id, kinds=None, only=None):
            calls.append(only)
            if len(calls) == 1:
                # The person ticks two albums in the picker, in two clicks,
                # while the first import is still going.
                self.assertFalse(li.start(self.app, row.id, only={"albums": [album]}))
                self.assertFalse(li.start(self.app, row.id, only={"albums": [album, other]}))
                self.assertIn(str(row.id), li._runs)
            return {}

        with mock.patch.object(li, "run", run):
            self.assertTrue(li.start(self.app, row.id))
        self.assertEqual(calls, [None, {"albums": [album, other]}])
        # The run is over and nothing is left behind.
        self.assertNotIn(str(row.id), li._runs)
        self.assertEqual(li._pending, {})

    def test_a_plain_second_start_is_still_refused_and_queues_nothing(self):
        row = self.account()
        calls = []

        def run(app, account_id, kinds=None, only=None):
            calls.append(only)
            self.assertFalse(li.start(self.app, row.id))
            return {}

        with mock.patch.object(li, "run", run):
            li.start(self.app, row.id)
        self.assertEqual(calls, [None])


class UnlinkedDuringARunTestCase(_AccountCase):
    def test_a_run_stops_at_the_batch_its_account_was_unlinked_in(self):
        row = self.account()

        def unlink():
            ProviderAccount.delete().where(ProviderAccount.id == row.id).execute()
            li.forget_account(row.id)

        source = _Source(3 * li.BATCH["tracks"], during=unlink)
        with mock.patch.object(li, "source_for", return_value=source), mock.patch.object(
            li, "_yield"
        ):
            report = li.run(self.app, row.id, kinds=["tracks"])
        self.assertEqual(len(source.applied), 1, "it went on importing after the unlink")
        self.assertEqual(report["reason"], "gone")
        self.assertEqual(
            LibraryItem.select().where(LibraryItem.account == str(row.id)).count(), 0
        )

    def test_a_run_that_goes_to_its_end_still_writes_its_report(self):
        row = self.account()
        source = _Source(li.BATCH["tracks"] + 1)
        with mock.patch.object(li, "source_for", return_value=source), mock.patch.object(
            li, "_yield"
        ):
            report = li.run(self.app, row.id, kinds=["tracks"])
        self.assertEqual(report["added"], {"tracks": li.BATCH["tracks"] + 1})
        self.assertEqual(len(source.applied), 2)
        last = li.options(ProviderAccount.get_by_id(row.id))["last"]
        self.assertEqual(last["added"], report["added"])


class WatcherTurnsTestCase(_AccountCase):
    def test_the_watchers_accounts_take_turns(self):
        """Six accounts due together (boot, the same hour): ``DUE_AT_ONCE`` of
        them work, the others wait without a connection. Counted, not timed:
        every run records how many were inside with it."""
        accounts = [f"compte-{n}" for n in range(6)]  # ``run`` is replaced: no row is read
        inside, peak, done = [0], [0], threading.Semaphore(0)
        lock = threading.Lock()
        gate = threading.Barrier(li.DUE_AT_ONCE)

        def run(app, account_id, kinds=None, only=None):
            with lock:
                inside[0] += 1
                peak[0] = max(peak[0], inside[0])
            try:
                gate.wait(10)  # held until DUE_AT_ONCE runs are inside together
            except threading.BrokenBarrierError:
                pass
            with lock:
                inside[0] -= 1
            done.release()
            return {}

        self.app.testing = False
        try:
            with mock.patch.object(li, "run", run), mock.patch.object(
                li, "open_connection"
            ), mock.patch.object(li, "close_connection"):
                for account in accounts:
                    self.assertTrue(li.start(self.app, account, background=True))
                for _ in accounts:
                    self.assertTrue(done.acquire(timeout=20), "a run never ended")
        finally:
            self.app.testing = True
        self.assertEqual(peak[0], li.DUE_AT_ONCE)

    def test_the_watcher_starts_its_accounts_in_the_background(self):
        row = self.account()
        with mock.patch.object(li, "start") as start:
            li.run_due(self.app)
        mine = [c for c in start.call_args_list if str(c.args[1]) == str(row.id)]
        self.assertEqual(len(mine), 1)
        self.assertEqual(mine[0].kwargs, {"background": True})


class YoutubeArtistNameTestCase(_AccountCase):
    def test_an_accented_capital_is_the_same_artist(self):
        """SQLite's ``LOWER`` only folds A–Z: "Édith Piaf" never matched."""
        Artist.create(id=ids.artist_uuid(9), name="Édith Piaf", deezer_id="9")
        Artist.create(id=ids.artist_uuid(8), name="Ólafur Arnalds", deezer_id="8")
        source = li.YoutubeSource.__new__(li.YoutubeSource)
        items = [
            {"ref": "UCpiaf", "name": "ÉDITH PIAF"},
            {"ref": "UColafur", "name": "ólafur arnalds"},
            {"ref": "UCnew", "name": "Nouvelle"},
            {"ref": "UCnew2", "name": "NOUVELLE"},
        ]
        from .test_deezer import count_statements

        with count_statements() as many:
            source.apply("artists", items, self.bob)
        self.assertEqual(Artist.select().count(), 3)
        self.assertEqual(
            self.stars(StarredArtist, self.bob),
            {
                str(ids.artist_uuid(9)),
                str(ids.artist_uuid(8)),
                str(ids.youtube_artist_uuid("UCnew")),
            },
        )
        # One read of the artists for the batch, not a scan per channel.
        self.assertLess(many["SELECT"], 6 * len(items))
