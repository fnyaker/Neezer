# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A transaction that reads before it writes opens with ``write_atomic()``.

With a deferred ``BEGIN``, SQLite refuses it « database is locked » at once when
anybody wrote in between, whatever ``busy_timeout`` says. Saving an imported
playlist failed that way, a few times in a thousand: the person saw
« L'enregistrement a échoué (OperationalError) ».
"""

import ast
import os
import re
import threading
import unittest
from unittest import mock

from neezer.db import Meta, Playlist, PlaylistTrack, Track, User, close_connection, open_connection
from neezer.webui import playlist_import

from .testbase import TestBase

ROOT = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "neezer")
WAIT = 30

READ = re.compile(
    r"\.select\(|get_or_none\(|\bUser\[|_meta_get\(|_server_row\(|live_count\(|\._locked\("
    r"|account_deleted\(|\b[A-Z]\w+\.get\("
)
WRITE = re.compile(
    r"\.(create|insert|insert_many|update|delete|save|delete_instance|execute|bump_version|bump_members|revoke)\("
)


def deferred_reads_first(source):
    """Lines of the ``db.atomic()`` blocks whose first database call is a read."""
    out = []
    for node in ast.walk(ast.parse(source)):
        if not isinstance(node, ast.With):
            continue
        if not any(ast.unparse(i.context_expr) == "db.atomic()" for i in node.items):
            continue
        for statement in node.body:
            text = ast.unparse(statement)
            read, write = READ.search(text), WRITE.search(text)
            if read is None and write is None:
                continue
            # The arguments of a call are read before it writes; a SELECT inside
            # an UPDATE's own condition is one statement, and a write.
            if "User[" in text or (read and (write is None or read.start() < write.start())):
                out.append(node.lineno)
            break
    return out


class GuardTestCase(unittest.TestCase):
    def test_nothing_reads_first_under_a_deferred_begin(self):
        found = []
        for folder, _dirs, files in os.walk(ROOT):
            for name in files:
                if name.endswith(".py"):
                    path = os.path.join(folder, name)
                    with open(path, encoding="utf-8") as fh:
                        found += [f"{os.path.relpath(path, ROOT)}:{n}" for n in deferred_reads_first(fh.read())]
        self.assertEqual(found, [], "open these with db.write_atomic()")

    def test_the_guard_sees_what_it_is_for(self):
        head = "with db.atomic():\n    "
        self.assertTrue(deferred_reads_first(head + "a = A.get_or_none(A.id == 1)\n    a.save()"))
        self.assertTrue(deferred_reads_first(head + "Playlist.create(user=User[uid])"))
        self.assertFalse(deferred_reads_first(head + "A.update(x=1).where(A.id.in_(B.select())).execute()"))


class SaveImportTestCase(TestBase):
    __with_webui__ = True

    def test_somebody_writing_while_an_import_is_saved_only_waits(self):
        app = self._TestBase__app
        from neezer.db import Album, Artist, Folder

        root = Folder.create(root=True, name="r", path="/r")
        artist = Artist.create(name="A")
        track = Track.create(
            title="T", artist=artist, album=Album.create(name="B", artist=artist), disc=1, number=1,
            duration=10, bitrate=320, path="/r/t.flac", last_modification=0, root_folder=root, folder=root,
        )
        user = User.get(name="alice")
        job = {"source_label": "Ailleurs", "state": "saving", "playlist_id": None, "error": None}
        create, others, wrote = Playlist.create, [], []

        def meanwhile(**fields):
            # The transaction has read who it is for: now somebody else writes.
            def write():
                with app.app_context():
                    open_connection(reuse=True)
                    try:
                        Meta.create(key="meanwhile", value="x")
                        wrote.append(1)
                    finally:
                        close_connection()

            other = threading.Thread(target=write, daemon=True)
            other.start()
            other.join(1.0)  # written now, or waiting for the save to end
            others.append(other)
            return create(**fields)

        with mock.patch.object(playlist_import.Playlist, "create", meanwhile):
            saver = threading.Thread(
                target=playlist_import._run_save, args=(app, job, [str(track.id)], "L", user.id, False, None)
            )
            saver.start()
            saver.join(WAIT)
        others[0].join(WAIT)
        self.assertEqual((job["state"], job["error"], wrote), ("saved", None, [1]))
        self.assertEqual(PlaylistTrack.select().where(PlaylistTrack.playlist == job["playlist_id"]).count(), 1)


if __name__ == "__main__":
    unittest.main()
