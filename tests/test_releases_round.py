# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""releases: ONE round a night for the whole server, for the accounts in use.

An artist followed by several people is asked once, an account nobody has used
for a month costs nothing and loses nothing, and whoever comes back is served at
the next tick instead of the next night.
"""

import datetime
from unittest import mock

from neezer import releases
from neezer.db import Artist, ArtistWatch, Meta, StarredArtist, User, now

from .test_audit_releases_retry import _Releases


class DueTestCase(_Releases):
    def test_a_daily_round_starts_at_night_and_a_shorter_one_follows_the_clock(self):
        at = datetime.datetime(2026, 12, 22, 19, 0)
        self.assertEqual(releases.due_before(24, at), datetime.datetime(2026, 12, 22, 4, 0))
        self.assertEqual(
            releases.due_before(24, at.replace(hour=3)), datetime.datetime(2026, 12, 21, 4, 0)
        )
        self.assertEqual(releases.due_before(48, at), datetime.datetime(2026, 12, 21, 4, 0))
        self.assertEqual(releases.due_before(6, at), at - datetime.timedelta(hours=6))

    def test_nothing_chosen_means_once_a_day_and_a_choice_is_kept(self):
        self.assertEqual(releases.settings()["every"], 24)
        Meta.create(key=releases.KEY_EVERY, value="6")
        self.assertEqual(releases.settings()["every"], 6)


class RoundTestCase(_Releases):
    def setUp(self):
        super().setUp()
        Meta.insert(key=releases.KEY_CLOSE, value="0").on_conflict_replace().execute()
        Meta.insert(key=releases.KEY_LISTENED, value="0").on_conflict_replace().execute()
        StarredArtist.delete().execute()
        self.both = Artist.create(name="Followed by both", deezer_id=9001)
        self.hers = Artist.create(name="Followed by one", deezer_id=9002)
        self.one, self.two = (
            User.create(name=n, mail="", password="x", salt="abcdef", last_login=now())
            for n in ("round-one", "round-two")
        )
        for user, artist in ((self.one, self.both), (self.two, self.both), (self.two, self.hers)):
            StarredArtist.create(user=user, starred=artist)

    def asked(self):
        """The artists one pass asks the releases of."""
        real, refs = self.fake.artist_releases, []

        def spy(ref, *args, **kw):
            refs.append(str(ref))
            return real(ref, *args, **kw)

        with mock.patch.object(self.fake, "artist_releases", spy):
            self.run_job()
        return sorted(refs)

    def leave(self, user, days):
        User.update(last_login=now() - datetime.timedelta(days=days)).where(User.id == user.id).execute()

    def test_an_artist_two_people_follow_is_asked_once_a_day(self):
        self.assertEqual(self.asked(), ["9001", "9002"])
        self.assertEqual(self.asked(), [])
        self._later(hours=24)
        self.assertEqual(self.asked(), ["9001", "9002"])

    def test_an_account_unused_for_a_month_costs_nothing_and_comes_back_whole(self):
        self.asked()
        self.leave(self.two, 31)
        self._later(hours=48)
        self.assertEqual(self.asked(), ["9001"])
        row = ArtistWatch.get(ArtistWatch.ref == "9002")
        self.assertIsNotNone(row.linked, "its weekly read is not thrown away")
        self.leave(self.two, 0)
        self.assertEqual(self.asked(), ["9002"], "back: at this tick, not tonight")

    def test_listening_without_signing_in_counts_and_no_date_is_not_absence(self):
        self.leave(self.two, 400)
        User.update(last_play_date=now()).where(User.id == self.two.id).execute()
        self.assertIn(self.two.id, releases.active_users())
        User.update(last_login=None, last_play_date=None).where(User.id == self.two.id).execute()
        self.assertIn(self.two.id, releases.active_users())
        User.update(disabled=True).where(User.id == self.two.id).execute()
        self.assertNotIn(self.two.id, releases.active_users())

    def test_an_artist_nobody_follows_leaves_the_watch(self):
        self.asked()
        StarredArtist.delete().where(StarredArtist.starred == self.hers).execute()
        self.asked()
        self.assertEqual([w.ref for w in ArtistWatch.select()], ["9001"])
