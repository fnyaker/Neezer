# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Who may use which provider, for what (plan multi-provider §15).

The rules, in order:

1. what is archived on the server is everybody's: nothing on disk is filtered
   here (private uploads keep their owner rule, elsewhere);
2. a PERSONAL feature (an account's favourites, its playlists) is served to the
   account's holder only, and cannot be lent;
3. a SHARED feature is served to the holder of an account that provides it, and
   to whoever a grant names: ``all``, a group (``g:<id>``) or a person
   (``u:<id>``). A grant on feature ``*`` covers the whole account; a grant
   naming a feature replaces it for that feature, so a feature added later
   inherits the account's setting instead of being closed in silence;
4. which account serves is chosen per request (``serving``): one's own first,
   then the server's, then one lent by somebody else, then the provider's
   anonymous use for what it answers without any account (lot P3).

Everything is read in one go and kept until a version in ``Meta`` moves
(checked once a second at most), so a check is a few dictionary lookups: it
runs on every request that might reach a provider.

No source is named here: each one declares whether it has an anonymous use and
whether the server may hold an account of its own there (``Provider.anonymous_use``,
``server_account``). Both are lent to ``all`` once per server — what everybody
had before the grants existed, and what a source just installed is for — then
never again: an admin who closes one keeps it closed.
"""

from __future__ import annotations

import logging
import threading
import time

from .providers import features as F
from .providers.base import AUDIO, INFO_ROLE

logger = logging.getLogger(__name__)

VERSION_KEY = "acc.v"
BOOT_KEY = "acc.boot"
SERVER_GRANT_KEY = "acc.server_grant"
CACHE_SECONDS = 1.0
ALL = "all"
SERVER = "server"
ANONYMOUS = ""  # the account column of a provider's anonymous use
# The one subject of a FEATURE row that names nobody: « only the holder » for
# that feature. A feature without a row follows the account (`*`), so an empty
# list cannot be stored as no row. Never in `subjects_for`, so `_granted` is
# False for it as it stands; `grants_of` reads it back as `[]`, and
# `parse_subject` refuses it from a client (not a uuid).
NOBODY = "none"

_lock = threading.Lock()
_state = None  # (checked monotonic, database, version, Snapshot)
_booted = {}  # database -> the source ids whose first run is known done there


class Snapshot:
    """The grants, the accounts and the groups, as dictionaries."""

    def __init__(self):
        # (provider, account) -> {feature: frozenset(subjects)}
        self.grants = {}
        # provider -> [(account id, owner user id or None, mode)]
        self.accounts = {}
        # user id -> frozenset(group ids)
        self.groups = {}
        # account ids whose credential was last seen refused: they serve nobody
        self.refused = frozenset()
        # users whose account is disabled: they serve nobody
        self.disabled = frozenset()

    def has_server_account(self, provider=None):
        """Is a row there for the server's own account (of ``provider``)?"""
        held = [self.accounts.get(provider, ())] if provider else self.accounts.values()
        return any(m == SERVER for rows in held for _a, _o, m in rows)

    def subjects_for(self, user_id):
        out = {ALL}
        if user_id:
            out.add(f"u:{user_id}")
            out.update(f"g:{g}" for g in self.groups.get(user_id, ()))
        return out

    def owns(self, user_id, provider):
        return any(owner == user_id for _a, owner, _m in self.accounts.get(provider, ()))

    def holds_server(self, user_id, provider):
        return any(
            owner == user_id and mode == SERVER for _a, owner, mode in self.accounts.get(provider, ())
        )

    def _granted(self, key, feature, mine):
        per = self.grants.get(key)
        if not per:
            return False
        who = per.get(feature)
        if who is None:
            who = per.get(F.ANY)
        return bool(who) and not who.isdisjoint(mine)

    def serving(self, user_id, provider, feature):
        """Which accounts may serve ``user_id`` for ``feature``, best first
        (lot P3): their own account, then the server's (held or lent), then
        somebody else's that is lent to them, then the provider's anonymous
        use (``ANONYMOUS``) where the feature needs no account. Account ids."""
        if user_id and user_id in self.disabled:
            return []
        if F.is_personal(feature):
            # Their own favourites and playlists: the holder of an account, no one else.
            if not user_id:
                return []
            return [a for a, owner, _m in self.accounts.get(provider, ()) if owner == user_id]
        mine = self.subjects_for(user_id)
        own, server, lent = [], [], []
        for acc, owner, mode in self.accounts.get(provider, ()):
            if acc in self.refused:
                continue
            if user_id and owner == user_id:
                (server if mode == SERVER else own).append(acc)
            elif self._granted((provider, acc), feature, mine):
                (server if mode == SERVER else lent).append(acc)
        out = own + server + lent
        if anonymous_answers(provider, feature) and self._granted(
            (provider, ANONYMOUS), feature, mine
        ):
            out.append(ANONYMOUS)
        return out

    def allowed(self, user_id, provider, feature):
        return bool(self.serving(user_id, provider, feature))


def anonymous_answers(provider_id, feature) -> bool:
    """Does ``provider_id`` answer ``feature`` without any account? From its
    declaration (``auth: none``); a provider whose class is not at hand is
    taken at its word that it has an anonymous use."""
    spec = _declared(provider_id)
    if spec is None:
        return True
    entry = spec.get(feature)
    return entry is not None and entry["auth"] == F.AUTH_NONE


def _app():
    from flask import current_app, has_app_context

    return current_app if has_app_context() else None


def _sources() -> dict:
    """``{id: provider}``: the sources of sound this server knows, and the ones
    it ships with whatever its registry holds (a tool has none)."""
    from .providers.builtin import SOURCES

    registry = getattr(_app(), "providers", None)
    found = registry.all() if registry is not None else ()
    out = {
        p.id: p for p in found
        if AUDIO in p.capabilities and p.role != INFO_ROLE and p.id != "local"
    }
    for cls in SOURCES:
        out.setdefault(cls.id, cls)
    return out


def _of_the_server() -> list:
    """The sources where the server may hold an account of its own."""
    from .providers.builtin import SOURCES

    registry = getattr(_app(), "providers", None)
    known = registry.all() if registry is not None else []
    ids = {p.id for p in known}
    return [p for p in [*known, *(c for c in SOURCES if c.id not in ids)] if p.server_account]


_DECLARED = {}  # a provider (object or class) -> what it declares


def _declared(provider_id):
    from .providers.builtin import SOURCES

    registry = getattr(_app(), "providers", None)
    provider = registry.get(provider_id) if registry is not None else None
    if provider is None:
        provider = next((c for c in SOURCES if c.id == provider_id), None)
    if provider is None:
        return None
    # A built-in's declaration is its class's: one entry, whoever asks.
    key = type(provider) if not isinstance(provider, type) else provider
    if key not in SOURCES:
        return F.declared(provider)
    if key not in _DECLARED:
        _DECLARED[key] = F.declared(key)
    return _DECLARED[key]


def _uid(user):
    if user is None:
        return None
    value = getattr(user, "id", user)
    return str(value) if value is not None else None


def _meta_get(key):
    from .db import Meta

    row = Meta.get_or_none(Meta.key == key)
    return row.value if row is not None else None


def _meta_set(key, value):
    from peewee import IntegrityError

    from .db import Meta, db

    if Meta.get_or_none(Meta.key == key) is None:
        # Two first requests after an upgrade both find the key missing. The
        # loser's INSERT is refused: inside a savepoint, so its transaction
        # stays usable (PostgreSQL), and it falls through to the UPDATE
        # instead of failing — which emptied its whole snapshot.
        try:
            with db.atomic():
                Meta.create(key=key, value=value)
            return
        except IntegrityError:  # nosec B110 - the other request won: update below
            pass
    Meta.update(value=value).where(Meta.key == key).execute()


def bump():
    """Tell every process the grants changed."""
    _meta_set(VERSION_KEY, str(time.time_ns()))
    invalidate()


def invalidate():
    global _state
    with _lock:
        _state = None


def _load():
    from .db import ProviderAccount, ProviderGrant, User, UserGroupMember

    snap = Snapshot()
    for provider, account, feature, subject in ProviderGrant.select(
        ProviderGrant.provider, ProviderGrant.account, ProviderGrant.feature, ProviderGrant.subject
    ).tuples():
        snap.grants.setdefault((provider, account), {}).setdefault(feature, set()).add(subject)
    for key, per in snap.grants.items():
        snap.grants[key] = {f: frozenset(s) for f, s in per.items()}
    refused = set()
    for acc, provider, owner, mode, status in ProviderAccount.select(
        ProviderAccount.id, ProviderAccount.provider, ProviderAccount.user, ProviderAccount.mode,
        ProviderAccount.status,
    ).tuples():
        snap.accounts.setdefault(provider, []).append(
            (str(acc), str(owner) if owner is not None else None, mode)
        )
        if status == "auth" and mode != SERVER:
            # The server's account has its own health check; a personal one
            # whose ARL was refused stops serving until it is linked again.
            refused.add(str(acc))
    snap.refused = frozenset(refused)
    groups = {}
    for group, user in UserGroupMember.select(UserGroupMember.group, UserGroupMember.user).tuples():
        groups.setdefault(str(user), set()).add(str(group))
    snap.groups = {u: frozenset(g) for u, g in groups.items()}
    snap.disabled = frozenset(
        str(uid) for uid, in User.select(User.id).where(User.disabled == True).tuples()
    )
    return snap


def _database():
    """Which database the snapshot was read from: a process can open another
    one (the tests do, one per test), and a snapshot never crosses over."""
    from .db import db

    obj = db.obj
    token = getattr(obj, "_ns_access", None)
    if token is None:
        # Marked on the object itself: an id() is reused once the previous
        # database object is collected.
        token = object()
        try:
            obj._ns_access = token
        except AttributeError:
            return id(obj)
    return token


def snapshot() -> Snapshot:
    global _state
    now = time.monotonic()
    state = _state
    where = _database()
    running = _running()
    if (
        state is not None
        and state[1] == where
        and now - state[0] < CACHE_SECONDS
        and all(state[3].has_server_account(pid) for pid in running)
    ):
        return state[3]
    try:
        done = _booted.get(where, frozenset())
        if not done.issuperset(_sources()):
            if not done and _meta_get(BOOT_KEY) is None:
                bootstrap()
            _booted[where] = done | open_anonymous(done)
        version = _meta_get(VERSION_KEY)
        if state is not None and state[1] == where and state[2] == version:
            snap = state[3]
        else:
            snap = _load()
        for pid in running:
            if snap.has_server_account(pid):
                continue
            # It runs and no row says whose account it is: the first run
            # happened before its credential arrived (saved later, or a proxy
            # built after the app), or the row went with its holder (a deleted
            # user). It is the server's account, open as it always was.
            ensure_server_account(provider=pid)
            version = _meta_get(VERSION_KEY)
            snap = _load()
        if ensure_default_server_grant():
            version = _meta_get(VERSION_KEY)
            snap = _load()
    except Exception as exc:
        # No table yet (a tool on an old database) or no database at all: keep
        # the last grants this process read, and close everything when it never
        # managed to read any. Opening the server's account to the world on a
        # failed read would undo the very rule this module enforces.
        logger.warning("access: could not read the grants: %s", exc)
        if state is not None and state[1] == where:
            return state[3]
        return Snapshot()
    with _lock:
        _state = (now, where, version, snap)
    return snap


def can(user, provider_id, feature) -> bool:
    """May ``user`` use ``feature`` of ``provider_id``? Instant after the
    first call of the second."""
    return snapshot().allowed(_uid(user), provider_id, feature)


def features_for(user, provider) -> list:
    """The features of ``provider`` (an object) ``user`` may use, for the SPA."""
    snap = snapshot()
    uid = _uid(user)
    return [f for f in F.declared(provider) if snap.allowed(uid, provider.id, f)]


# -- the first run, and the server's account ----------------------------------


def _server_owner(source):
    """Who holds the server's account: the user its configuration names, else
    the first admin by name (deterministic), else nobody."""
    from .db import User

    app = _app()
    name = source.server_holder(app) if app is not None else None
    if name:
        # str(): IniConfig turns a name that looks numeric into a number, and
        # PostgreSQL does not compare a text column with one.
        row = User.get_or_none(User.name == str(name))
        if row is not None:
            return row
    return User.select().where(User.admin == True).order_by(User.name).first()  # noqa: E712


def _running() -> list:
    """The sources whose server account is in use right now."""
    app = _app()
    return [p.id for p in _of_the_server() if p.server_running(app)] if app is not None else []


def ensure_server_account(owner=None, grant_all=True, provider=None):
    """The row of the server's own account at ``provider`` (by default the one
    source where it may hold one), created if missing. Returns it."""
    from .db import ProviderAccount, ProviderGrant, now, write_atomic

    source = next(p for p in _of_the_server() if provider in (None, p.id))
    pid = source.id
    row = (
        ProviderAccount.select()
        .where(ProviderAccount.provider == pid, ProviderAccount.mode == SERVER)
        .first()
    )
    owner = owner if owner is not None else _server_owner(source)
    if row is not None and row.user_id is not None:
        return row
    with write_atomic():
        existing = None
        if owner is not None:
            # The holder may already have linked a personal account: that row
            # becomes the server's (one account per person and provider).
            existing = ProviderAccount.get_or_none(
                ProviderAccount.provider == pid, ProviderAccount.user == owner
            )
        if row is not None:
            if existing is not None and existing.id != row.id:
                if row.secret:
                    existing.secret = row.secret
                existing.mode = SERVER
                existing.save()
                ProviderGrant.delete().where(
                    ProviderGrant.provider == pid,
                    ProviderGrant.account == str(row.id),
                ).execute()
                row.delete_instance()
                row = existing
            else:
                row.user = owner
                row.save()
        elif existing is not None:
            existing.mode = SERVER
            existing.save()
            row = existing
        else:
            row = ProviderAccount.create(
                provider=pid, user=owner, label="Compte du serveur", mode=SERVER,
                status="ok", created=now(),
            )
        if grant_all:
            ProviderGrant.insert(
                provider=pid, account=str(row.id), feature=F.ANY, subject=ALL
            ).on_conflict_ignore().execute()
    bump()
    return row


def ensure_default_server_grant() -> bool:
    """Lend the server's own accounts to everybody, once per database.

    The account existed before the grant system on some servers (and
    ``ensure_server_account`` returned early when it already had a holder), so
    a new member could not even fetch a sound the admin had just linked. This
    is the one-time repair; a later deliberate restriction stays removed
    because the key is written only once.
    """
    from .db import ProviderAccount, ProviderGrant, write_atomic

    if _meta_get(SERVER_GRANT_KEY) is not None:
        return False
    rows = list(ProviderAccount.select().where(ProviderAccount.mode == SERVER))
    with write_atomic():
        if _meta_get(SERVER_GRANT_KEY) is not None:
            return False
        for row in rows:
            ProviderGrant.insert(
                provider=row.provider, account=str(row.id), feature=F.ANY, subject=ALL
            ).on_conflict_ignore().execute()
        _meta_set(SERVER_GRANT_KEY, "1")
    if rows:
        bump()
    return bool(rows)


def _open(source):
    """The source's anonymous use, lent to everybody, unless somebody already
    said who may have it."""
    from .db import ProviderGrant

    mine = (ProviderGrant.provider == source.id) & (ProviderGrant.account == ANONYMOUS)
    if ProviderGrant.get_or_none(mine) is None:
        ProviderGrant.insert(
            provider=source.id, account=ANONYMOUS, feature=F.ANY, subject=ALL
        ).on_conflict_ignore().execute()


def bootstrap():
    """The first run on a server: what everybody had before §15, written down
    as grants. Runs once (``acc.boot``), and never takes anything away."""
    from .db import write_atomic

    with write_atomic():
        if _meta_get(BOOT_KEY) is not None:
            return
        for source in _sources().values():
            if source.anonymous_key == BOOT_KEY:
                _open(source)
        _meta_set(BOOT_KEY, "1")
    app = _app()
    for source in _of_the_server():
        if app is not None and source.server_configured(app):
            ensure_server_account(provider=source.id)
    bump()


def open_anonymous(done=frozenset()) -> frozenset:
    """Each source's anonymous use, opened once per server: what it answers
    without an account (Deezer's public catalogue, a source just installed).
    Never again once written, so an admin who closes it keeps it closed.
    Returns the ids seen to."""
    from .db import write_atomic

    changed = False
    sources = _sources()
    for pid, source in sources.items():
        key = source.anonymous_key or f"acc.anon.{pid}"
        if pid in done or key == BOOT_KEY or not source.anonymous_use:
            continue
        if _meta_get(key) is not None:
            continue
        with write_atomic():
            if _meta_get(key) is not None:
                continue
            _open(source)
            _meta_set(key, "1")
            changed = True
    if changed:
        bump()
    return frozenset(sources)


# -- editing -----------------------------------------------------------------


def parse_subject(value):
    """``all``, ``g:<uuid>`` or ``u:<uuid>``, checked against the database;
    None when it names nothing."""
    import uuid

    from .db import User, UserGroup

    value = str(value or "")
    if value == ALL:
        return ALL
    kind, _, ident = value.partition(":")
    try:
        ident = str(uuid.UUID(ident))
    except (ValueError, AttributeError):
        return None
    if kind == "g" and UserGroup.get_or_none(UserGroup.id == ident) is not None:
        return f"g:{ident}"
    if kind == "u" and User.get_or_none(User.id == ident) is not None:
        return f"u:{ident}"
    return None


def set_grants(provider_id, account, feature, subjects):
    """Replace who may use ``feature`` (or ``*``) of an account. ``subjects``
    None removes the per-feature row so the feature follows the account's
    setting again (refused for ``*``); an empty list is « the holder only »
    (a ``NOBODY`` row for a feature, no row for ``*``)."""
    from .db import ProviderGrant, db

    if feature != F.ANY and feature not in F.CATALOGUE:
        raise ValueError("unknown feature")
    if F.is_personal(feature):
        raise ValueError("a personal feature is never lent")
    with db.atomic():
        ProviderGrant.delete().where(
            ProviderGrant.provider == provider_id,
            ProviderGrant.account == account,
            ProviderGrant.feature == feature,
        ).execute()
        if subjects is None:
            if feature == F.ANY:
                raise ValueError("the account's own setting cannot be removed")
        else:
            subjects = sorted(set(subjects) - {NOBODY})
            if not subjects and feature != F.ANY:
                # Nobody but the holder, for this feature: a row, or the feature
                # would follow the account again. `*` keeps no row (its
                # meaning since the first release).
                subjects = [NOBODY]
            for subject in subjects:
                ProviderGrant.create(
                    provider=provider_id, account=account, feature=feature, subject=subject
                )
    bump()


def grants_of(provider_id, account) -> dict:
    """``{feature: sorted subjects}`` for one account (or the anonymous use)."""
    per = snapshot().grants.get((provider_id, account), {})
    return {f: sorted(s - {NOBODY}) for f, s in per.items()}


def forget_subject(subject):
    """A group or a person is gone: their grants go with them."""
    from .db import ProviderGrant

    ProviderGrant.delete().where(ProviderGrant.subject == subject).execute()
    bump()


def forget_account(account_id):
    from .db import ProviderGrant

    ProviderGrant.delete().where(ProviderGrant.account == str(account_id)).execute()
    bump()
