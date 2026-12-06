# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Accounts, music folders and scrobblers under the cases an audit found.

The account tests all have the same shape: a row is read, something slow
happens (an argon2 round, a request to a scrobbler), another request changes
ANOTHER column of the same row meanwhile, and the first one writes. What the
other request wrote must still be there.
"""

import os
import shutil
import tempfile
from unittest import mock

import requests

from neezer import lastfm, listenbrainz
from neezer.db import ClientPrefs, Folder, User
from neezer.managers import user as user_module
from neezer.managers.folder import FolderManager
from neezer.managers.user import UserManager

from .frontend.frontendtestbase import FrontendTestBase
from .test_lan_crypto import LanDatabaseCase


def _meanwhile(user_id):
    """Another request's write, landing while this one holds a stale row."""
    User.update(mail="pendant@example.org", lan_serial=7).where(
        User.id == user_id
    ).execute()


def _kept(test, user_id):
    row = User.get(User.id == user_id)
    test.assertEqual(row.mail, "pendant@example.org")
    test.assertEqual(row.lan_serial, 7)
    return row


class NarrowUserWritesTestCase(LanDatabaseCase):
    def test_a_rename_keeps_what_another_request_wrote(self):
        stale = User.get(User.id == self.bob.id)
        _meanwhile(self.bob.id)
        UserManager.rename(stale, "bobby")
        self.assertEqual(_kept(self, self.bob.id).name, "bobby")

    def test_an_admin_password_reset_keeps_what_another_request_wrote(self):
        stale = User.get(User.id == self.bob.id)
        epoch = stale.session_epoch or 0
        _meanwhile(self.bob.id)
        UserManager.change_password2(stale, "N0uveau-mot")
        row = _kept(self, self.bob.id)
        self.assertEqual(row.session_epoch, epoch + 1)
        self.assertIsNotNone(UserManager.try_auth("bob", "N0uveau-mot"))

    def test_a_password_change_keeps_what_was_written_during_the_hash(self):
        real = UserManager._hash_fields

        def slow_hash(password):
            _meanwhile(self.bob.id)
            return real(password)

        with mock.patch.object(UserManager, "_hash_fields", staticmethod(slow_hash)):
            UserManager.change_password(self.bob.id, "B0bbb", "N0uveau-mot")
        _kept(self, self.bob.id)
        self.assertIsNotNone(UserManager.try_auth("bob", "N0uveau-mot"))
        self.assertIsNone(UserManager.try_auth("bob", "B0bbb"))

    def test_the_login_backfill_keeps_what_was_written_during_the_verify(self):
        User.update(password_clear=None).where(User.id == self.bob.id).execute()
        real = user_module.encrypt_password

        def slow_encrypt(password):
            _meanwhile(self.bob.id)
            return real(password)

        with mock.patch.object(user_module, "encrypt_password", slow_encrypt):
            self.assertIsNotNone(UserManager.try_auth("bob", "B0bbb"))
        self.assertTrue(_kept(self, self.bob.id).password_clear)

    def test_an_admin_toggle_keeps_what_another_request_wrote(self):
        real = UserManager._locked

        def stale_lock(uid):
            row = real(uid)
            _meanwhile(self.bob.id)
            return row

        with mock.patch.object(UserManager, "_locked", staticmethod(stale_lock)):
            UserManager.update_guarded(self.bob.id, self.alice, disabled=True)
        self.assertTrue(_kept(self, self.bob.id).disabled)


class ScrobblerTestCase(LanDatabaseCase):
    def _html(self, status=200):
        response = requests.Response()
        response.status_code = status
        response._content = b"<html>502 Bad Gateway</html>"
        return response

    def test_lastfm_unlink_keeps_what_another_request_wrote(self):
        stale = User.get(User.id == self.bob.id)
        _meanwhile(self.bob.id)
        lastfm.LastFm({"api_key": "k", "secret": "s"}, stale).unlink_account()
        _kept(self, self.bob.id)

    def test_listenbrainz_unlink_keeps_what_another_request_wrote(self):
        stale = User.get(User.id == self.bob.id)
        _meanwhile(self.bob.id)
        listenbrainz.ListenBrainz({"api_url": "https://lb.invalid"}, stale).unlink_account()
        _kept(self, self.bob.id)

    def test_a_lastfm_answer_that_is_not_json_is_a_failed_call_not_a_crash(self):
        """A proxy's HTML error page. The Subsonic ``scrobble`` route calls this
        inline: an exception here is a 500 and the listen is not recorded."""
        client = lastfm.LastFm({"api_key": "k", "secret": "s"}, self.bob)
        with mock.patch("requests.get", return_value=self._html()):
            self.assertEqual(
                client.link_account("jeton"), (False, "Error connecting to LastFM")
            )
        track = self.make_tracks(1)[0]
        User.update(lastfm_session="s").where(User.id == self.bob.id).execute()
        client = lastfm.LastFm(
            {"api_key": "k", "secret": "s"}, User.get(User.id == self.bob.id)
        )
        with mock.patch("requests.post", return_value=self._html()) as post:
            client.scrobble(track, 1_700_000_000)
        self.assertEqual(post.call_count, 1)

    def test_a_lastfm_error_without_a_number_is_logged_not_raised(self):
        client = lastfm.LastFm({"api_key": "k", "secret": "s"}, self.bob)
        response = requests.Response()
        response.status_code = 200
        response._content = b'{"error": "9", "message": "Invalid session key"}'
        with mock.patch("requests.get", return_value=response):
            ok, message = client.link_account("jeton")
        self.assertFalse(ok)
        self.assertIn("Invalid session key", message)
        self.assertFalse(User.get(User.id == self.bob.id).lastfm_status)

    def test_a_listenbrainz_error_page_is_a_failed_call_not_a_crash(self):
        client = listenbrainz.ListenBrainz({"api_url": "https://lb.invalid"}, self.bob)
        with mock.patch("requests.get", return_value=self._html(502)):
            self.assertEqual(
                client.link_account("jeton"),
                (False, "Error connecting to ListenBrainz"),
            )
        with mock.patch("requests.get", return_value=self._html(200)):
            self.assertEqual(
                client.link_account("jeton"),
                (False, "Error connecting to ListenBrainz"),
            )

    def test_listenbrainz_gets_the_duration_in_milliseconds(self):
        track = self.make_tracks(1)[0]  # 200 s
        User.update(listenbrainz_session="jeton").where(
            User.id == self.bob.id
        ).execute()
        client = listenbrainz.ListenBrainz(
            {"api_url": "https://lb.invalid"}, User.get(User.id == self.bob.id)
        )
        sent = []

        def post(url, headers=None, data=None, timeout=None):
            sent.append(__import__("json").loads(data))
            response = requests.Response()
            response.status_code = 200
            response._content = b'{"status": "ok"}'
            return response

        with mock.patch("requests.post", side_effect=post):
            client.now_playing(track)
            client.scrobble(track, 1_700_000_000)
        self.assertEqual(len(sent), 2)
        for body in sent:
            info = body["payload"][0]["track_metadata"]["additional_info"]
            self.assertEqual(info["duration_ms"], 200_000)


class FolderPrefixTestCase(LanDatabaseCase):
    def setUp(self):
        super().setUp()
        self.media = tempfile.mkdtemp(prefix="folders-", dir=self.directory)
        for name in ("music", "music2", "music-live", "mus", "music/rock"):
            os.makedirs(os.path.join(self.media, name))

    def tearDown(self):
        shutil.rmtree(self.media, ignore_errors=True)
        super().tearDown()

    def test_a_sibling_whose_name_starts_the_same_is_another_folder(self):
        FolderManager.add("Musique", os.path.join(self.media, "music"))
        FolderManager.add("Deux", os.path.join(self.media, "music2"))
        FolderManager.add("Live", os.path.join(self.media, "music-live"))
        FolderManager.add("Court", os.path.join(self.media, "mus"))
        self.assertEqual(Folder.select().where(Folder.root).count(), 4)

    def test_a_folder_inside_or_around_a_registered_one_is_still_refused(self):
        FolderManager.add("Musique", os.path.join(self.media, "music"))
        with self.assertRaises(ValueError):
            FolderManager.add("Rock", os.path.join(self.media, "music", "rock"))
        with self.assertRaises(ValueError):
            FolderManager.add("Encore", os.path.join(self.media, "music"))
        with self.assertRaises(ValueError):
            FolderManager.add("Tout", self.media)


class LegacyClientPrefsTestCase(FrontendTestBase):
    def setUp(self):
        super().setUp()
        self.alice = User.get(User.name == "alice")
        self._login("alice", "Alic3")

    def test_a_bitrate_that_is_not_a_number_is_refused_not_a_500(self):
        ClientPrefs.create(user=self.alice, client_name="tests", bitrate=128)
        rv = self.client.post(
            "/user/me", data={"tests_format": "mp3", "tests_bitrate": "abc"}
        )
        self.assertEqual(rv.status_code, 200)
        prefs = ClientPrefs[self.alice, "tests"]
        self.assertEqual(prefs.bitrate, 128)
        self.assertIsNone(prefs.format)

    def test_a_client_named_with_an_underscore_is_edited_and_deleted(self):
        ClientPrefs.create(user=self.alice, client_name="my_player")
        rv = self.client.post(
            "/user/me", data={"my_player_format": "mp3", "my_player_bitrate": "96"}
        )
        self.assertEqual(rv.status_code, 200)
        prefs = ClientPrefs[self.alice, "my_player"]
        self.assertEqual((prefs.format, prefs.bitrate), ("mp3", 96))
        self.client.post("/user/me", data={"my_player_delete": "on"})
        self.assertEqual(ClientPrefs.select().count(), 0)

    def test_changing_the_mail_keeps_what_another_request_wrote(self):
        # The row the decorator loaded is stale by the time the handler saves.
        original = User.save

        def save(row, *args, **kwargs):
            User.update(lan_serial=7).where(User.id == row.id).execute()
            return original(row, *args, **kwargs)

        with mock.patch.object(User, "save", save):
            self.client.post("/user/me/changemail", data={"mail": "a@example.org"})
        row = User.get(User.id == self.alice.id)
        self.assertEqual(row.mail, "a@example.org")
        self.assertEqual(row.lan_serial, 7)
