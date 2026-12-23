# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The LAN trust chain under the cases an audit found it wrong in.

Every test drives ``neezer.lan`` the way the routes do, on a throwaway SQLite
database, with real Ed25519 proofs. No clock is slept on: the only time that
moves is ``lan.now``, patched.
"""

import base64
import json
import time
from datetime import timedelta
from unittest import mock

from Crypto.Signature import eddsa

from neezer import lan
from neezer.db import (
    LanDevice,
    LanDeviceKey,
    LanFriend,
    Meta,
    Playlist,
    PlaylistTrack,
    User,
)
from neezer.managers.user import UserManager

from .test_deezer import count_statements
from .test_lan_crypto import LanDatabaseCase


def _key(number):
    key = eddsa.import_private_key(number.to_bytes(32, "big"))
    return key, key.public_key().export_key(format="raw").hex()


def _enroll(user, key, pubkey, device_id=None):
    at = int(time.time())
    message = lan.enroll_message(lan.subject_hex(user), pubkey, at)
    proof = base64.b64encode(eddsa.new(key, "rfc8032").sign(message)).decode()
    return lan.enroll(
        user,
        pubkey=pubkey,
        name="Appareil",
        platform="desktop",
        at=at,
        proof=proof,
        device_id=device_id,
    )


def _later(days):
    real = lan.now
    return mock.patch.object(lan, "now", lambda: real() + timedelta(days=days))


def _roster(user):
    state = lan.roster_state(user)
    answer = lan.roster_answer(user, state)
    return answer["etag"], json.loads(base64.b64decode(answer["roster"]["body"]))


class DeletedAccountTestCase(LanDatabaseCase):
    def test_every_key_of_a_deleted_account_is_refused_until_it_expires(self):
        first, first_pub = _key(41)
        second, second_pub = _key(42)
        gone, gone_pub = _key(43)
        device = _enroll(self.bob, first, first_pub)["device_id"]
        _enroll(self.bob, second, second_pub, device_id=device)  # renewed: two keys
        lan.revoke_device(self.bob, _enroll(self.bob, gone, gone_pub)["device_id"])
        other, other_pub = _key(44)
        _enroll(self.alice, other, other_pub)
        _keys, serial = lan.revocation_state()

        UserManager.delete_guarded(self.bob.id, self.alice)

        self.assertEqual(LanDeviceKey.select().count(), 1, "the rows went with the account")
        expected = sorted(bytes.fromhex(k) for k in (first_pub, second_pub, gone_pub))
        keys, after = lan.revocation_state()
        self.assertEqual(keys, expected)
        self.assertGreater(after, serial, "peers replace a list only when it is newer")
        # The key does not come back under another account.
        with self.assertRaises(lan.Refused) as refused:
            _enroll(self.alice, first, first_pub)
        self.assertEqual(refused.exception.code, "key_revoked")
        with _later(lan.credential_days() + 1):
            self.assertEqual(lan.revoked_pubkeys(), [])
            lan.expire_devices()
        self.assertFalse(Meta.select().where(Meta.key.startswith(lan.GONE_PREFIX)).exists())

    def test_the_list_costs_one_statement(self):
        key, pubkey = _key(45)
        _enroll(self.bob, key, pubkey)
        UserManager.delete(self.bob.id)
        with count_statements() as counts:
            self.assertEqual(lan.revoked_pubkeys(), [bytes.fromhex(pubkey)])
        self.assertEqual(sum(counts.values()), 1, counts)


class RevocationWindowTestCase(LanDatabaseCase):
    def test_a_key_renewed_then_revoked_stays_listed_until_its_last_credential_ends(
        self,
    ):
        """A device renews with the SAME key every day. Its credential of day 20
        is valid until day 50, so a revocation must name the key until then —
        not until day 30, the end of the first credential."""
        key, pubkey = _key(1)
        first = _enroll(self.bob, key, pubkey)
        with _later(20):
            _enroll(self.bob, key, pubkey, device_id=first["device_id"])
            lan.revoke_device(self.bob, first["device_id"])
        device = LanDevice.get(LanDevice.id == first["device_id"])
        row = LanDeviceKey.get(LanDeviceKey.pubkey == pubkey)
        self.assertEqual(row.not_after, device.not_after)
        with _later(31):
            self.assertIn(bytes.fromhex(pubkey), lan.revoked_pubkeys())
        with _later(51):
            self.assertNotIn(bytes.fromhex(pubkey), lan.revoked_pubkeys())

    def test_a_retired_key_keeps_its_own_expiry(self):
        """The rule the insert-if-missing protected: a rotation never extends
        the key that was left behind."""
        old_key, old_pub = _key(2)
        new_key, new_pub = _key(3)
        first = _enroll(self.bob, old_key, old_pub)
        end = LanDeviceKey.get(LanDeviceKey.pubkey == old_pub).not_after
        with _later(10):
            _enroll(self.bob, new_key, new_pub, device_id=first["device_id"])
        self.assertEqual(LanDeviceKey.get(LanDeviceKey.pubkey == old_pub).not_after, end)

    def test_a_key_another_device_retired_cannot_be_enrolled_elsewhere(self):
        """A key has ONE history row, tied to the device that first held it. On
        another device it would never be named by that device's revocation."""
        UserManager.add("carol", "Car0lxx")
        carol = User.get(User.name == "carol")
        old_key, old_pub = _key(4)
        new_key, new_pub = _key(5)
        first = _enroll(self.alice, old_key, old_pub)
        _enroll(self.alice, new_key, new_pub, device_id=first["device_id"])

        with self.assertRaises(lan.Refused) as refused:
            _enroll(carol, old_key, old_pub)
        self.assertEqual(refused.exception.code, "key_in_use")
        self.assertEqual(refused.exception.status, 409)
        self.assertEqual(LanDevice.select().where(LanDevice.user == carol).count(), 0)

        # The device that retired it may still go back to it.
        again = _enroll(self.alice, old_key, old_pub, device_id=first["device_id"])
        self.assertEqual(again["device_id"], first["device_id"])

    def test_enrol_then_revoke_in_a_loop_is_bounded_per_account(self):
        """Each revoked device keeps a row and an entry in the 4 096-key
        revocation list until its credential ends. One account must not be able
        to fill that list (which would push other accounts' revoked keys out)."""
        refused = None
        made = 0
        for index in range(lan.MAX_DEVICE_ROWS + 5):
            key, pubkey = _key(100 + index)
            try:
                answer = _enroll(self.bob, key, pubkey)
            except lan.Refused as exc:
                refused = exc
                break
            made += 1
            lan.revoke_device(self.bob, answer["device_id"])
        self.assertIsNotNone(refused, "the loop was never refused")
        self.assertEqual(refused.code, "too_many_devices")
        self.assertEqual(refused.status, 409)
        self.assertEqual(made, lan.MAX_DEVICE_ROWS)
        self.assertGreaterEqual(lan.MAX_DEVICE_ROWS, lan.MAX_DEVICES)
        # Another account is not concerned.
        key, pubkey = _key(999)
        _enroll(self.alice, key, pubkey)
        # And the rows free themselves when the credentials end.
        with _later(lan.credential_days() + 1):
            key, pubkey = _key(998)
            _enroll(self.bob, key, pubkey)


class RosterFreshnessTestCase(LanDatabaseCase):
    def _share(self, owner, friend, playlist):
        lan.add_friend(owner, friend.name)
        lan.set_scope(owner, str(friend.id), all_=False, playlists=[str(playlist.id)])

    def test_a_title_added_to_a_shared_playlist_moves_the_serial(self):
        """The device holds a roster and asks with its ETag on every launch. A
        304 there means it never learns the new title; and the Rust client only
        replaces a roster whose serial GREW."""
        playlist = Playlist.create(user=self.alice, name="Route")
        self.make_tracks(3, playlist=playlist)
        self._share(self.alice, self.bob, playlist)
        etag, body = _roster(self.alice)
        self.assertEqual(len(body["shares_to"][0]["playlists"][0]["tracks"]), 3)
        # Nothing changed: the validator holds.
        self.assertEqual(lan.roster_etag(lan.roster_state(self.alice)), etag)

        extra = self.make_tracks(1)[0]
        PlaylistTrack.create(playlist=playlist, track=extra, index=3)

        self.assertNotEqual(lan.roster_etag(lan.roster_state(self.alice)), etag)
        after_etag, after = _roster(self.alice)
        self.assertGreater(after["serial"], body["serial"])
        self.assertEqual(len(after["shares_to"][0]["playlists"][0]["tracks"]), 4)
        # And it settles: the same content keeps one validator.
        self.assertEqual(lan.roster_etag(lan.roster_state(self.alice)), after_etag)

    def test_a_deleted_shared_playlist_moves_the_serial(self):
        playlist = Playlist.create(user=self.alice, name="Route")
        self.make_tracks(2, playlist=playlist)
        self._share(self.alice, self.bob, playlist)
        etag, body = _roster(self.alice)
        playlist.delete_instance(recursive=True)
        after_etag, after = _roster(self.alice)
        self.assertNotEqual(after_etag, etag)
        self.assertGreater(after["serial"], body["serial"])
        self.assertEqual(after["shares_to"][0]["playlists"], [])

    def test_a_playlist_the_sharer_can_no_longer_read_leaves_the_roster(self):
        """bob shared carol's PUBLIC playlist; carol makes it private. bob can no
        longer read it, so his devices must stop handing its titles out."""
        UserManager.add("carol", "Car0lxx")
        carol = User.get(User.name == "carol")
        playlist = Playlist.create(user=carol, name="Publique", public=True)
        self.make_tracks(2, playlist=playlist)
        self._share(self.bob, self.alice, playlist)
        etag, body = _roster(self.bob)
        self.assertEqual(len(body["shares_to"][0]["playlists"]), 1)

        Playlist.update(public=False).where(Playlist.id == playlist.id).execute()

        after_etag, after = _roster(self.bob)
        self.assertEqual(after["shares_to"][0]["playlists"], [])
        self.assertNotEqual(after_etag, etag)
        self.assertGreater(after["serial"], body["serial"])

    def test_deleting_an_account_moves_its_friends_rosters(self):
        UserManager.add("dave", "Dav3xxx")
        dave = User.get(User.name == "dave")
        lan.add_friend(self.bob, "dave")
        lan.add_friend(dave, "bob")
        etag, body = _roster(self.bob)
        self.assertEqual(len(body["shares_to"]), 1)
        self.assertEqual(len(body["trusted_by"]), 1)

        UserManager.delete_guarded(dave.id, self.alice)

        self.assertEqual(LanFriend.select().count(), 0)
        after_etag, after = _roster(self.bob)
        self.assertEqual(after["shares_to"], [])
        self.assertEqual(after["trusted_by"], [])
        self.assertNotEqual(after_etag, etag)
        self.assertGreater(after["serial"], body["serial"])

    def test_an_enrolment_answers_the_validator_the_next_sync_sends(self):
        """The Rust client derives its first ETag from the serials an enrolment
        carries: they must be the ones the roster route then computes."""
        playlist = Playlist.create(user=self.alice, name="Route")
        self.make_tracks(2, playlist=playlist)
        self._share(self.alice, self.bob, playlist)
        key, pubkey = _key(7)
        answer = _enroll(self.alice, key, pubkey)
        serial = json.loads(base64.b64decode(answer["roster"]["body"]))["serial"]
        state = lan.roster_state(self.alice)
        self.assertEqual(state["serial"], serial)
