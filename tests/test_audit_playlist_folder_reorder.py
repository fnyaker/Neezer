# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Reordering a folder while one of its playlists is being moved away.

The reorder read the folder's residents, then wrote from that read. A playlist
another request of the same person moved out in between was still "a resident
the client omitted": it was inserted again, collided with the row the move
had just written (the key is (user, playlist)) — a 500, and the new order
lost. The other request is played here at the exact point it hurt: right
after the read.
"""

import uuid
from unittest import mock

from neezer.db import PlaylistPlacement
from neezer.webui import playlist_folders as pf

from .test_playlist_folders import _FolderCase


class ReorderDuringMoveTestCase(_FolderCase):
    def test_a_playlist_moved_away_meanwhile_is_not_a_500(self):
        a = self._folder("A")
        b = self._folder("B")
        first, second, moving = (self._playlist(n) for n in ("a1", "a2", "X"))
        for i, pl in enumerate((first, second, moving)):
            self._place(pl, folder=uuid.UUID(a["id"]), position=i)
        real = pf._residents
        moved = []

        def residents_then_the_other_request(user, fid):
            answer = real(user, fid)
            if not moved:
                # PUT B/order [X], committed between this read and the write.
                moved.append(
                    PlaylistPlacement.update(folder=uuid.UUID(b["id"]), position=0)
                    .where(PlaylistPlacement.playlist == moving.id)
                    .execute()
                )
            return answer

        with mock.patch.object(pf, "_residents", residents_then_the_other_request):
            rv = self.client.put(
                "/api/playlist-folders/%s/order" % a["id"],
                json={"playlists": [str(second.id), str(first.id)]},
            )
        self.assertEqual(moved, [1])
        self.assertEqual(rv.status_code, 200, rv.get_data(as_text=True))
        placed = self._placements()
        # One row per playlist, and the order asked for is kept.
        self.assertEqual(len(placed), 3)
        self.assertEqual(sum(1 for pid, _f in placed if pid == str(moving.id)), 1)
        self.assertEqual(placed[(str(second.id), a["id"])], 0)
        self.assertEqual(placed[(str(first.id), a["id"])], 1)
