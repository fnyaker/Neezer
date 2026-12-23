# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Which providers exist, which are on, and in what order they are asked.

``app.providers`` is one ``Registry``. Built-in providers register themselves
when the application is created, third parties through the
``neezer.providers`` entry-point group, so a provider can be added without
touching this repository. The order and the on/off switches live in ``Meta``
(``prov.order``, ``prov.<id>.on``; keys stay under 32 characters) and survive a
restart. Switching a provider off erases nothing: what is archived plays.
"""

import logging
import threading
import time
from importlib import metadata

from . import quality
from .base import AUDIO, INFO_ROLE, MAIN, RELATED, Provider, check_declared
from .errors import CapabilityMissing

logger = logging.getLogger(__name__)

ENTRY_POINT_GROUP = "neezer.providers"
# The pre-rebrand group. A provider package installed before the upgrade still
# advertises itself here, and losing it would silently switch a working feature
# off; both groups are read, the new one last so it wins on a duplicate id.
LEGACY_ENTRY_POINT_GROUP = "supysonic.providers"
ORDER_KEY = "prov.order"
CACHE_SECONDS = 1.0


def _on_key(provider_id):
    return f"prov.{provider_id}.on"


class MetaStore:
    """Settings in the ``Meta`` table (the default, what the server uses)."""

    def get(self, key):
        from ..db import Meta

        row = Meta.get_or_none(Meta.key == key)
        return row.value if row is not None else None

    def get_many(self, keys):
        """``{key: value}`` of the keys that are set, in one statement."""
        from ..db import Meta

        keys = list(keys)
        if not keys:
            return {}
        return dict(Meta.select(Meta.key, Meta.value).where(Meta.key.in_(keys)).tuples())

    def set(self, key, value):
        from ..db import Meta

        row = Meta.get_or_none(Meta.key == key)
        if row is None:
            Meta.create(key=key, value=value)
        else:
            row.value = value
            row.save()


class MemoryStore:
    """Settings in a dict, for tests and for code that has no database."""

    def __init__(self):
        self.values = {}

    def get(self, key):
        return self.values.get(key)

    def get_many(self, keys):
        return {key: self.values[key] for key in keys if key in self.values}

    def set(self, key, value):
        self.values[key] = value


class Registry:
    def __init__(self, store=None):
        self._store = store if store is not None else MetaStore()
        self._providers = {}  # id -> Provider, in registration order
        self._lock = threading.Lock()
        self._cache = None  # (when, order list, {id: bool or None})

    # -- registration ----------------------------------------------------------

    def register(self, provider):
        """Register a ``Provider`` instance, or a class that takes no argument.
        A second provider under the same id is refused."""
        if isinstance(provider, type):
            provider = provider()
        check_declared(provider)
        with self._lock:
            if provider.id in self._providers:
                raise ValueError(f"provider {provider.id!r} is already registered")
            self._providers[provider.id] = provider
        self._cache = None
        return provider

    def load_entry_points(self):
        """Register what the ``neezer.providers`` group offers. The pre-rebrand
        ``supysonic.providers`` group is read too, so an installed provider
        survives the upgrade. A module that fails to load, or that is
        malformed, is logged and skipped: a broken third-party package must not
        stop the server from starting."""
        points = []
        for group in (ENTRY_POINT_GROUP, LEGACY_ENTRY_POINT_GROUP):
            try:
                points.extend(metadata.entry_points(group=group))
            except Exception:
                logger.exception("could not list the %s entry points", group)
        loaded = []
        for point in points:
            try:
                provider = point.load()
                if (
                    point.group == LEGACY_ENTRY_POINT_GROUP
                    and getattr(provider, "id", None) in self._providers
                ):
                    continue
                loaded.append(self.register(provider))
            except Exception:
                logger.exception("provider entry point %r ignored", point.name)
        return loaded

    # -- lookup ----------------------------------------------------------------

    def get(self, provider_id):
        return self._providers.get(provider_id)

    def all(self):
        """Every registered provider, enabled or not, in registration order."""
        return list(self._providers.values())

    def ordered(self):
        """Every registered provider in the person's order; the ones the order
        does not name follow, in registration order."""
        order, _ = self._settings()
        rank = {pid: i for i, pid in enumerate(order)}
        tail = len(rank)
        return sorted(
            self._providers.values(), key=lambda p: rank.get(p.id, tail)
        )

    def enabled(self):
        """The ordered providers that are switched on."""
        return [p for p in self.ordered() if self.is_enabled(p.id)]

    def is_enabled(self, provider_id):
        provider = self._providers.get(provider_id)
        if provider is None:
            return False
        own = provider.switch()
        if own is not None:
            return own
        _, flags = self._settings()
        flag = flags.get(provider_id)
        if flag is not None:
            return flag
        # Never switched by anybody: on, unless it needs a credential nobody
        # has given yet.
        return not provider.requires_credentials or provider.configured()

    def require(self, provider_id, capability):
        """The provider ``provider_id``, which must declare ``capability``."""
        provider = self._providers.get(provider_id)
        if provider is None:
            raise CapabilityMissing(f"no provider {provider_id!r}", provider=provider_id)
        if capability not in provider.capabilities:
            raise CapabilityMissing(
                f"{provider_id} does not provide {capability!r}", provider=provider_id
            )
        return provider

    def with_capability(self, capability):
        """The enabled providers, in order, that declare ``capability``."""
        return [p for p in self.enabled() if capability in p.capabilities]

    # -- the sources of sound (Réglages → Sources, plan §3) -------------------

    def ceiling(self, provider_id):
        """The best note ``provider_id`` can deliver (``quality.Quality``)."""
        provider = self._providers.get(provider_id)
        return quality.from_offer(getattr(provider, "ceiling", None) or None)

    def _best_first(self, provider_id):
        note = self.ceiling(provider_id)
        return (-note.cls, -note.effective_kbps)

    def sound(self):
        """Every provider that delivers sound, in the order they are asked: the
        admin's, and for the ones it does not name (nobody ordered yet, or one
        installed since), the ones that can lead first, then the best quality.
        The files already on the server are not a source to order."""
        order, _ = self._settings()
        rank = {pid: i for i, pid in enumerate(order)}
        tail = len(rank)
        reg = {pid: i for i, pid in enumerate(self._providers)}
        found = [
            p
            for p in self._providers.values()
            if AUDIO in p.capabilities and p.role != INFO_ROLE and p.id != "local"
        ]
        return sorted(
            found,
            key=lambda p: (
                rank.get(p.id, tail),
                p.role != MAIN,
                self._best_first(p.id),
                reg[p.id],
            ),
        )

    def main(self):
        """The main source: the first one switched on that is made to lead (a
        whole catalogue: search, pages, sound). When none is on, the first one
        switched on that declares it can lead ALONE (``Provider.leads_alone``).
        None when there is neither."""
        on = [p for p in self.sound() if self.is_enabled(p.id)]
        return next((p for p in on if p.role == MAIN), None) or next(
            (p for p in on if p.leads_alone), None
        )

    def can_lead(self, provider_id):
        """Whether the person may put this source first today: it is made to
        lead, or it can lead alone and nothing made to lead is on."""
        return provider_id in self._providers and self._may_go_first(provider_id, None)

    def stands_first(self, provider_id):
        """Whether it stands as a main source and not as a fallback: made to
        lead, or leading alone right now."""
        p = self._providers.get(provider_id)
        return p is not None and (p.role == MAIN or p is self.main())

    def catalogues(self):
        """The sources whose releases, neighbours and pages the screens show: the
        ones that stand first. A fallback only finds what the main one lacks."""
        return [
            p for p in self._providers.values()
            if RELATED in p.capabilities and self.is_enabled(p.id) and self.stands_first(p.id)
        ]

    def fallbacks(self):
        """The other sources switched on, in the order they are asked when the
        main one has nothing for a title."""
        lead = self.main()
        return [p for p in self.sound() if p is not lead and self.is_enabled(p.id)]

    def is_fallback(self, provider_id):
        return any(p.id == provider_id for p in self.fallbacks())

    def by_quality(self, provider_ids):
        """``provider_ids`` best quality first; equal notes keep the sources'
        order (quality trumps the order, the order breaks ties: plan §3)."""
        place = {p.id: i for i, p in enumerate(self.sound())}
        ids = list(provider_ids)
        return sorted(
            ids, key=lambda pid: (self._best_first(pid), place.get(pid, len(place)), ids.index(pid))
        )

    def check_sources(self, order=None, enabled=None):
        """Why ``set_sources(order, enabled)`` would refuse, in French for the
        person, or ``""``. The route answers with THIS, never with an
        exception's text (which can carry a stack trace to a browser)."""
        sound = {p.id: p for p in self.sound()}
        if order is not None:
            ids = list(dict.fromkeys(pid for pid in order if pid in sound))
            if ids and not self._may_go_first(ids[0], enabled):
                return f"{sound[ids[0]].name} ne peut pas être la source principale"
        for pid in enabled or {}:
            if pid in sound and not sound[pid].switchable:
                return f"{sound[pid].name} n'a pas d'interrupteur"
        return ""

    def _may_go_first(self, provider_id, enabled):
        """``can_lead``, counting the switches of this very change."""
        p = self._providers[provider_id]
        if p.role == MAIN:
            return True
        on = enabled or {}
        return bool(p.leads_alone) and not any(
            x.role == MAIN and on.get(x.id, self.is_enabled(x.id)) for x in self.sound()
        )

    def set_sources(self, order=None, enabled=None):
        """What Réglages → Sources saves: the sources in order (main first) and
        which are on. Ids that are not sources are ignored; what
        ``check_sources`` refuses raises ValueError. Nothing is written unless
        all of it is valid."""
        refused = self.check_sources(order, enabled)
        if refused:
            raise ValueError(refused)
        sound = {p.id: p for p in self.sound()}
        if order is not None:
            ids = list(dict.fromkeys(pid for pid in order if pid in sound))
            rest = [p.id for p in self.ordered() if p.id not in ids]
            self.set_order(ids + rest)
        for pid, on in (enabled or {}).items():
            if pid in sound:
                self.set_enabled(pid, bool(on))

    # -- settings --------------------------------------------------------------

    def set_order(self, provider_ids):
        ids = []
        for pid in provider_ids:
            if pid in self._providers and pid not in ids:
                ids.append(pid)
        # Meta.value is 256 characters: 16 + a comma per id, so fourteen ids.
        value = ",".join(ids)
        if len(value) > 256:
            raise ValueError("too many providers in the order")
        self._store.set(ORDER_KEY, value)
        self._cache = None

    def set_enabled(self, provider_id, on):
        if provider_id not in self._providers:
            raise KeyError(provider_id)
        if self._providers[provider_id].toggle(on):
            self._cache = None
            return
        self._store.set(_on_key(provider_id), "1" if on else "0")
        self._cache = None

    def _settings(self):
        """``(order, {id: bool})`` read from the store, kept a second: it is
        read for every provider on every search."""
        cached = self._cache
        now = time.monotonic()
        if cached is not None and now - cached[0] < CACHE_SECONDS:
            return cached[1], cached[2]
        # One read for the order and every switch (it was one per provider).
        # A store written before ``get_many`` existed is read key by key.
        keys = [ORDER_KEY] + [_on_key(pid) for pid in self._providers]
        many = getattr(self._store, "get_many", None)
        if many is not None:
            values = many(keys)
        else:
            values = {key: self._store.get(key) for key in keys}
        raw = values.get(ORDER_KEY) or ""
        order = [x for x in raw.split(",") if x]
        flags = {}
        for pid in self._providers:
            value = values.get(_on_key(pid))
            flags[pid] = None if value is None else value == "1"
        self._cache = (now, order, flags)
        return order, flags
