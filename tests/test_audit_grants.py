# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Who may use one FEATURE of an account, when the answer is « nobody but the
holder » (audit webcomp06-02).

A feature with no row follows the account (`*`), so an empty list used to be
stored as no row at all: « Seulement le titulaire » came back as « Comme le
compte », and unticking the last person of a restricted feature opened it to
everyone the account is open to. An empty list for a feature is now one
`none` row, read back as `[]`; `null` still means « follow the account »."""

from neezer import access
from neezer.db import ProviderGrant

from .test_access import _Case


class EmptyFeatureGrantTestCase(_Case):
    def setUp(self):
        super().setUp()
        self.as_alice()
        self.acc = str(self.server_account().id)

    def serving(self, user, feature="stream"):
        access.invalidate()
        return access.snapshot().serving(str(user.id), "deezer", feature)

    def test_an_empty_feature_serves_the_holder_only(self):
        self.assertTrue(self.serving(self.bob))  # `*` is everyone
        j = self.grant("stream", [])
        self.assertEqual(j["grants"], {"*": ["all"], "stream": []})
        self.assertEqual(self.serving(self.bob), [])
        self.assertEqual(self.serving(self.carol), [])
        self.assertTrue(self.serving(self.alice))  # the holder keeps it
        self.assertTrue(self.serving(self.bob, "search"))  # other features follow `*`
        # what every client reads back: an empty list, never the sentinel
        dz = next(
            p for p in self.client.get("/api/access").get_json()["providers"] if p["id"] == "deezer"
        )
        self.assertEqual(dz["accounts"][0]["grants"]["stream"], [])

    def test_unticking_the_last_person_does_not_open_the_feature(self):
        self.grant("stream", [f"u:{self.bob.id}"])
        self.assertTrue(self.serving(self.bob))
        self.assertEqual(self.serving(self.carol), [])
        self.grant("stream", [])
        self.assertEqual(self.serving(self.bob), [])
        self.assertEqual(self.serving(self.carol), [])  # was: everyone, through `*`

    def test_null_still_follows_the_account(self):
        self.grant("stream", [])
        j = self.grant("stream", None)
        self.assertNotIn("stream", j["grants"])
        self.assertTrue(self.serving(self.bob))

    def test_the_whole_account_keeps_its_meaning(self):
        j = self.grant("*", [])
        self.assertEqual(j["grants"], {})  # no row: the holder only, as before
        self.assertEqual(self.serving(self.bob), [])
        self.assertFalse(
            ProviderGrant.select().where(ProviderGrant.subject == access.NOBODY).exists()
        )

    def test_a_client_cannot_send_the_sentinel(self):
        for subjects in (["none"], [access.NOBODY, "all"]):
            self.grant("stream", subjects, status=400)
        self.assertTrue(self.serving(self.bob))

    def test_rows_written_before_the_sentinel_serve_the_same_people(self):
        """The upgrade: a database written by the previous release (feature rows
        with real subjects, features without a row) answers exactly as before."""
        ProviderGrant.delete().where(ProviderGrant.account == self.acc).execute()
        for feature, subject in (
            ("*", f"u:{self.bob.id}"),
            ("search", "all"),
            ("stream", f"u:{self.carol.id}"),
        ):
            ProviderGrant.create(provider="deezer", account=self.acc, feature=feature, subject=subject)
        self.assertTrue(self.serving(self.bob, "track_info"))  # no row: follows `*`
        self.assertEqual(self.serving(self.carol, "track_info"), [])
        self.assertTrue(self.serving(self.carol, "search"))
        self.assertTrue(self.serving(self.carol, "stream"))
        self.assertEqual(self.serving(self.bob, "stream"), [])
        self.assertEqual(
            access.grants_of("deezer", self.acc),
            {"*": [f"u:{self.bob.id}"], "search": ["all"], "stream": [f"u:{self.carol.id}"]},
        )
