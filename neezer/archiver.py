# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Which source brings a title's file, and asking it to: every source, one way.

What a like, a playlist, the nightly sweep and « Télécharger » have in common.
They name rows; this finds each row's provider and calls its ``archive`` or
``queue_archive`` (``providers/base.py``). No caller knows a source by name, and
a new source is archived everywhere the day it is registered.

**Automatic archiving follows the main source** (``automatic``): what a like or
the sweep fetches unasked is limited to the sources that stand first. A
fallback's title is fetched when it is played or explicitly downloaded, as ever,
so a server with Deezer asks YouTube for nothing more than before.
"""

import itertools
import logging
import os
from uuid import UUID

from . import downloads, hits, sources
from .db import Track, TrackSource
from .deezer.workload import Priority
from .providers.base import SEARCH
from .providers.errors import ProviderError

logger = logging.getLogger(__name__)


def needs_file(row) -> bool:
    path = getattr(row, "path", None)
    return not path or not os.path.isfile(path)


def provider(app, provider_id):
    """The registered provider, or the built-in adapter over this very ``app``
    when the registry does not hold it (under test only the fake one is)."""
    registry = getattr(app, "providers", None)
    found = registry.get(provider_id) if registry is not None else None
    if found is not None:
        return found
    from .providers.builtin import unregistered

    return unregistered(app, provider_id)


def _searched(app):
    """The sources whose hits are asked for by themselves: the only ones that
    show a title before it has a row under an id that is not their own."""
    registry = getattr(app, "providers", None)
    found = registry.sound() if registry is not None else []
    known = {p.id for p in registry.all()} if registry is not None else set()
    found = found + [provider(app, pid) for pid in sources.LEGACY_COLUMNS if pid not in known]
    return [p for p in found if SEARCH in p.capabilities and not p.whole_page]


def hit_source(app, track_id):
    """Whose search hit this id is, when it is one still remembered and not a row
    yet; None otherwise. No statement, and nobody is asked."""
    try:
        tid = UUID(str(track_id))
    except (ValueError, AttributeError):
        return None
    return next((p for p in _searched(app) if p.recall_hit(app, tid) is not None), None)


def materialize(app, track_id):
    """The row behind a search hit's id, made from what the search said. Nothing
    is asked of the source; a hit no longer remembered, or whose source is
    switched off, is simply unknown."""
    source = hit_source(app, track_id)
    if source is None or not is_on(app, source):
        return None
    return hits.materialize(app, source, UUID(str(track_id)))


def is_on(app, source) -> bool:
    registry = getattr(app, "providers", None)
    if registry is not None and registry.get(source.id) is not None:
        return registry.is_enabled(source.id)
    return source.switch() is not False and source.configured()


def owners(tracks) -> dict:
    """``{track id: (provider id, ref)}``: who delivers each row. The legacy
    columns answer from the row itself; only the others are looked up, in one
    statement per 500. An upload has no owner and is absent."""
    out, others = {}, []
    for t in tracks:
        for pid, column in sources.LEGACY_COLUMNS.items():
            ref = getattr(t, column, None)
            if ref:
                out[t.id] = (pid, str(ref))
                break
        else:
            others.append(t.id)
    if others:
        for tid, found in sources.for_tracks(others).items():
            live = [s for s in found if not s.get("unavailable")] or found
            out[tid] = (live[0]["provider"], live[0]["ref"])
    return out


def automatic(app, provider_id) -> bool:
    """May this source be asked for a title nobody is playing or downloading?"""
    p = provider(app, provider_id)
    if p is None:
        return False
    registry = getattr(app, "providers", None)
    if registry is not None and registry.get(provider_id) is not None:
        return registry.stands_first(provider_id) and registry.is_enabled(provider_id)
    from .providers.base import MAIN

    return p.role == MAIN


def _others_lead(app) -> bool:
    """Is a source outside the two legacy columns worth looking up?"""
    registry = getattr(app, "providers", None)
    return registry is not None and any(
        p.id not in sources.LEGACY_COLUMNS and automatic(app, p.id) for p in registry.sound()
    )


def missing(app, tracks) -> list:
    """The rows with no file that an automatic pass may fetch."""
    wanted = [t for t in tracks if needs_file(t)]
    if not _others_lead(app):
        # No statement for a server on Deezer and YouTube: the row says it all.
        wanted = [t for t in wanted if any(getattr(t, c, None) for c in sources.LEGACY_COLUMNS.values())]
    owner = owners(wanted)
    answers = {}

    def may(pid):
        if pid not in answers:
            answers[pid] = automatic(app, pid)
        return answers[pid]

    return [t for t in wanted if t.id in owner and may(owner[t.id][0])]


def queue_refs(app, pairs, priority=Priority.BULK) -> int:
    """Queue ``(provider id, ref)`` pairs, each with its own provider, in order.
    Returns how many were accepted; raises the first provider's error when not
    one could be."""
    groups = {}
    for pid, ref in pairs:
        groups.setdefault(pid, []).append(ref)
    accepted, refused = 0, None
    for pid, refs in groups.items():
        p = provider(app, pid)
        if p is None:
            continue
        try:
            accepted += int(p.queue_archive(app, refs, priority) or 0)
        except ProviderError as exc:
            refused = refused or exc
    if refused is not None and not accepted:
        raise refused
    return accepted


def queue(app, tracks, priority=Priority.BULK) -> int:
    """Queue the rows an automatic pass may fetch. Best effort, never raises."""
    try:
        rows = missing(app, tracks)
        owner = owners(rows)
        return queue_refs(app, [owner[t.id] for t in rows], priority) if rows else 0
    except ProviderError as exc:
        logger.debug("nothing could be queued: %s", exc)
    except Exception:
        logger.warning("could not queue an archive", exc_info=True)
    return 0


def _ahead_from(app, browsing):
    """``row -> bool``: may this row's source be asked for what comes next in the
    same list? Decided from the row itself, without a statement."""
    answers = {}

    def may(pid):
        if pid is None:
            return not browsing and _others_lead(app)
        source = provider(app, pid)
        # Opened is not played: a source that bears one download at a time is
        # not spent on a list somebody is only looking at.
        if source is None or (browsing and source.archive_seats == 1):
            return False
        return automatic(app, pid)

    def follows(row):
        columns = sources.LEGACY_COLUMNS.items()
        pid = next((p for p, column in columns if getattr(row, column, None)), None)
        if pid not in answers:
            answers[pid] = may(pid)
        return answers[pid]

    return follows


def play_ahead(app, tracks, after=None, browsing=False) -> int:
    """Queue the first ``preload_count`` titles of a list somebody opened or
    plays, so that the next one starts at once. ``tracks`` is not read when
    nothing can follow ``after``, the title being played."""
    conf = app.config.get("DEEZER") or {}
    follows = _ahead_from(app, browsing)
    if not conf.get("preload", True) or (after is not None and not follows(after)):
        return 0
    rows = itertools.islice(filter(follows, tracks), int(conf.get("preload_count") or 2))
    return queue(app, list(rows), Priority.PREFETCH)


def archive(app, track) -> None:
    """Bring this row's file on disk now, from its own source."""
    pid, ref = owners([track])[track.id]
    provider(app, pid).archive(app, track, ref)


def pending(app) -> int:
    """Titles of every source not on disk yet, the ones downloading included."""
    return downloads.of(app).pending()


def sourced_clause(app):
    """The SQL condition « this row comes from a source that stands first »: what
    the archive is expected to hold, uploads and fallbacks aside."""
    registry = getattr(app, "providers", None)
    ids = [p.id for p in registry.sound() if registry.stands_first(p.id)] if registry is not None else []
    ids += [
        pid for pid in sources.LEGACY_COLUMNS
        if pid not in ids and (registry is None or registry.get(pid) is None)
        and provider(app, pid).role == "main"
    ]
    clause = None
    others = [pid for pid in ids if pid not in sources.LEGACY_COLUMNS]
    parts = [getattr(Track, sources.LEGACY_COLUMNS[pid]).is_null(False)
             for pid in ids if pid in sources.LEGACY_COLUMNS]
    if others:
        parts.append(Track.id.in_(
            TrackSource.select(TrackSource.track).where(TrackSource.provider.in_(others))
        ))
    for part in parts:
        clause = part if clause is None else (clause | part)
    return clause
