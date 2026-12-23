# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The player of a screen (« Diffuser », cast.py): its queue lives here.

A screen opened by a link has no account, no library and no memory: what it
plays next is decided on the server, so the phone that drives it can be locked
or gone (a Google Cast receiver keeps its queue for the same reason). The verbs
are the web store's own (webapp/src/lib/stores.js), said by the same commands as
every remote control (remote.py#OPS), with the same rules: what « précédent »
does after three seconds, what un-shuffling goes back to.

Pure: no database, no request. The clock is given, never read.
"""

from __future__ import annotations

import random

PREV_RESTARTS = 3.0  # s: past it, « précédent » starts the title again
MAX_QUEUE = 1000


def _key(track):
    return str((track or {}).get("deezer_id") or "")


def _row(rows, track):
    """The very object first (a title may be queued twice), else its id."""
    for i, t in enumerate(rows):
        if t is track:
            return i
    key = _key(track)
    return next((i for i, t in enumerate(rows) if _key(t) == key), -1)


def _window(tracks, start):
    """At most MAX_QUEUE titles, around the one that starts."""
    if len(tracks) <= MAX_QUEUE:
        return tracks, start
    at = min(max(0, start - MAX_QUEUE // 2), len(tracks) - MAX_QUEUE)
    return tracks[at : at + MAX_QUEUE], start - at


def _shuffled(rows):
    rows = list(rows)
    random.shuffle(rows)  # nosec B311 - an order to listen in, not a secret
    return rows


class CastPlayer:
    """One screen's player. ``run`` moves each time a title starts (the same one
    twice is two runs), ``jumped`` each time the position is set by hand."""

    FIELDS = (
        "queue", "orig", "index", "playing", "shuffle", "repeat", "volume", "muted",
        "context", "p", "run", "jumped", "queued",
    )

    def __init__(self):
        self.queue = []
        self.orig = None
        self.index = -1
        self.playing = False
        self.shuffle = False
        self.repeat = "off"
        self.volume = 1.0
        self.muted = False
        self.context = None
        self.p = 0.0  # the position at `at`
        self.at = 0.0
        self.moving = False  # the screen says sound is coming out
        self.duration = 0.0
        self.run = 0
        self.jumped = 0
        self.queued = 0  # moves with the queue

    # -- reading ----------------------------------------------------------------

    @property
    def track(self):
        return self.queue[self.index] if 0 <= self.index < len(self.queue) else None

    def length(self):
        return self.duration or float((self.track or {}).get("duration") or 0)

    def position(self, t):
        p = self.p + (max(0.0, t - self.at) if self.playing and self.moving else 0.0)
        d = self.length()
        return min(p, d) if d > 0 else p

    def upcoming(self, n):
        """The ``n`` titles that follow, the wrap of « tout répéter » included."""
        if self.index < 0 or n <= 0:
            return []
        rows = self.queue[self.index + 1 : self.index + 1 + n]
        if self.repeat == "all" and len(rows) < n:
            rows = rows + self.queue[: min(n - len(rows), self.index)]
        return rows

    # -- moving -----------------------------------------------------------------

    def _start(self, index, t, playing=True):
        self.index = index
        self.playing = playing
        self.p, self.at, self.moving = 0.0, t, False
        self.duration = 0.0
        self.run += 1

    def anchor(self, p, t, moving):
        self.p, self.at, self.moving = max(0.0, p), t, moving

    def _hold(self, t):
        """The position stops running at what it is now."""
        self.p, self.at = self.position(t), t

    def advance(self, t):
        """The next title, or False at the end of the queue."""
        if self.index + 1 < len(self.queue):
            self._start(self.index + 1, t)
        elif self.repeat == "all" and self.queue:
            self._start(0, t)
        else:
            return False
        return True

    def ended(self, t):
        """The title played to its end by itself."""
        if self.repeat == "one" and self.track:
            self._start(self.index, t)
        elif not self.advance(t):
            self.playing, self.moving = False, False
            self.p, self.at = 0.0, t

    # -- the commands ---------------------------------------------------------------

    def command(self, op, a, t):
        """Runs one vetted command (remote.py checked the arguments)."""
        getattr(self, "_do_" + op, lambda a, t: None)(a, t)

    def _do_play(self, a, t):
        if self.track and not self.playing:
            self._hold(t)
            self.playing = True

    def _do_pause(self, a, t):
        self._hold(t)
        self.playing = False

    def _do_toggle(self, a, t):
        self._do_pause(a, t) if self.playing else self._do_play(a, t)

    def _do_next(self, a, t):
        self.advance(t)

    def _do_prev(self, a, t):
        if self.track is None:
            return
        if self.position(t) > PREV_RESTARTS or self.index == 0:
            self._start(self.index, t)
        else:
            self._start(self.index - 1, t)

    def _do_seek(self, a, t):
        d = self.length()
        self.p = min(a["t"], max(0.0, d - 0.25)) if d > 0 else a["t"]
        self.at = t
        self.moving = False
        self.jumped += 1

    def _find(self, a):
        """The row the driver meant: at that index, else the nearest copy."""
        i, key = a["i"], a["id"]
        rows = [k for k, x in enumerate(self.queue) if _key(x) == key]
        return min(rows, key=lambda k: abs(k - i)) if rows else -1

    def _do_jump(self, a, t):
        i = self._find(a)
        if i >= 0:
            self._start(i, t)

    def _do_remove(self, a, t):
        i = self._find(a)
        if i < 0:
            return
        gone = self.queue[i]
        self.queue = self.queue[:i] + self.queue[i + 1 :]
        self.queued += 1
        if self.orig is not None:
            k = _row(self.orig, gone)
            if k >= 0:
                self.orig = self.orig[:k] + self.orig[k + 1 :]
        if not self.queue:
            self.orig = None
            self._start(-1, t, playing=False)
        elif i < self.index:
            self.index -= 1
        elif i == self.index:
            self._start(min(self.index, len(self.queue) - 1), t, self.playing)

    def _do_move(self, a, t):
        i = self._find(a)
        if i < 0:
            return
        to = max(0, min(len(self.queue) - 1, a["to"] + (i - a["i"])))
        if to == i:
            return
        q = list(self.queue)
        q.insert(to, q.pop(i))
        self.queue = q
        self.queued += 1
        if i == self.index:
            self.index = to
        elif i < self.index <= to:
            self.index -= 1
        elif to <= self.index < i:
            self.index += 1

    def _do_clear(self, a, t):
        self.queue = self.queue[: self.index + 1]
        self.orig = None
        self.queued += 1

    def _insert(self, tracks, at, orig_at, t):
        room = MAX_QUEUE - len(self.queue)
        tracks = tracks[: max(0, room)]
        if not tracks:
            return
        self.queue = self.queue[:at] + tracks + self.queue[at:]
        if self.orig is not None:
            self.orig = self.orig[:orig_at] + tracks + self.orig[orig_at:]
        self.queued += 1
        if self.index < 0:
            self._start(0, t)

    def _do_add(self, a, t):
        self._insert(a["tracks"], len(self.queue), len(self.orig or []), t)

    def _do_play_next(self, a, t):
        o = _row(self.orig, self.track) if self.orig is not None and self.track else -1
        self._insert(a["tracks"], self.index + 1, o + 1 if o >= 0 else len(self.orig or []), t)

    def _do_play_queue(self, a, t, shuffle=None):
        rows, start = _window(a["tracks"], a.get("start") or 0)
        if not rows:
            return
        start = max(0, min(start, len(rows) - 1))
        self.context = a.get("context")
        self.orig = None
        if self.shuffle:
            self.orig = rows
            rows = [rows[start]] + _shuffled(rows[:start] + rows[start + 1 :])
            start = 0
        self.queue = rows
        self.queued += 1
        self._start(start, t)

    def _do_shuffle_play(self, a, t):
        rows = a["tracks"][:MAX_QUEUE] if len(a["tracks"]) <= MAX_QUEUE else _shuffled(a["tracks"])[:MAX_QUEUE]
        if not rows:
            return
        self.shuffle = True
        self.context = a.get("context")
        self.orig = rows
        self.queue = _shuffled(rows)
        self.queued += 1
        self._start(0, t)

    def _do_volume(self, a, t):
        self.volume, self.muted = a["v"], False

    def _do_mute(self, a, t):
        self.muted = not self.muted

    def _do_repeat(self, a, t):
        self.repeat = {"off": "all", "all": "one", "one": "off"}.get(self.repeat, "off")

    def _do_shuffle(self, a, t):
        self.shuffle = not self.shuffle
        cur = self.track
        if cur is None:
            return
        self.queued += 1
        if self.shuffle:
            self.orig = self.queue
            self.queue = [cur] + _shuffled(self.queue[: self.index] + self.queue[self.index + 1 :])
            self.index = 0
            return
        base = self.orig if self.orig is not None else self.queue
        i = _row(base, cur)
        if i < 0:
            base, i = [cur] + base, 0
        self.queue, self.index, self.orig = base, i, None

    # -- keeping it across a restart ---------------------------------------------------

    def dump(self, t):
        """Asks nothing of the player: a copy, at the position it has now."""
        return {**{k: getattr(self, k) for k in self.FIELDS}, "p": self.position(t)}

    def load(self, saved):
        for k in self.FIELDS:
            if k in saved:
                setattr(self, k, saved[k])
        self.moving = False
