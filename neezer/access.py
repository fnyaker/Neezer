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

The upgrade must change nothing: the first time this runs on a server, the
server's Deezer account (its ARL where it always lived, the config or the
secret of its provider row) and YouTube's anonymous use are granted to
``all`` — exactly what everybody had.
"""

from __future__ import annotations

import logging
import threading
import time

from .providers import features as F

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

#: Providers whose anonymous use everybody had before §15, granted to ``all``
#: on the first run.
ANONYMOUS_DEFAULTS = ("youtube",)

#: Anonymous uses opened later, each once (lot P3: Deezer's public API, for the
#: features it answers without an account), granted to ``all`` like the first.
LATER_ANONYMOUS = (("deezer", "acc.anon.deezer"),)

_lock = threading.Lock()
_state = None  # (checked monotonic, database, version, Snapshot)
_booted = set()  # the databases whose first run is known done (weakly: tokens)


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

    def has_server_account(self):
        return any(m == SERVER for _a, _o, m in self.accounts.get("deezer", ()))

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


_DECLARED = {}


def _declared(provider_id):
    if provider_id not in _DECLARED:
        cls = None
        if provider_id == "deezer":
            from .providers.deezer import DeezerAdapter as cls
        elif provider_id == "youtube":
            from .providers.youtube import YoutubeAdapter as cls
        _DECLARED[provider_id] = F.declared(cls) if cls is not None else None
    return _DECLARED[provider_id]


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
    running = _deezer_running()
    if (
        state is not None
        and state[1] == where
        and now - state[0] < CACHE_SECONDS
        and not (running and not state[3].has_server_account())
    ):
        return state[3]
    try:
        if where not in _booted:
            if _meta_get(BOOT_KEY) is None:
                bootstrap()
            open_later_anonymous()
            _booted.add(where)
        version = _meta_get(VERSION_KEY)
        if state is not None and state[1] == where and state[2] == version:
            snap = state[3]
        else:
            snap = _load()
        if running and not snap.has_server_account():
            # Deezer runs and no row says whose account it is: the first run
            # happened before the ARL arrived (saved later, or a proxy built
            # after the app), or the row went with its holder (a deleted
            # user). It is the server's account, open as it always was.
            ensure_server_account()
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


def _server_owner():
    """Who holds the server's Deezer account: the configured sync user, else
    the first admin by name (deterministic), else nobody."""
    from flask import current_app, has_app_context

    from .db import User

    name = None
    if has_app_context():
        name = (current_app.config.get("DEEZER") or {}).get("sync_user")
    if name:
        # str(): IniConfig turns a name that looks numeric into a number, and
        # PostgreSQL does not compare a text column with one.
        row = User.get_or_none(User.name == str(name))
        if row is not None:
            return row
    return User.select().where(User.admin == True).order_by(User.name).first()  # noqa: E712


def _deezer_running() -> bool:
    from flask import current_app, has_app_context

    return has_app_context() and getattr(current_app, "deezer", None) is not None


def server_configured() -> bool:
    from flask import current_app, has_app_context

    if not has_app_context():
        return False
    if getattr(current_app, "deezer", None) is not None:
        return True
    from .deezer import stored_arl

    return bool(stored_arl() or (current_app.config.get("DEEZER") or {}).get("arl"))


def ensure_server_account(owner=None, grant_all=True):
    """The row of the server's Deezer account, created if missing.
    Returns it."""
    from .db import ProviderAccount, ProviderGrant, db, now

    row = (
        ProviderAccount.select()
        .where(ProviderAccount.provider == "deezer", ProviderAccount.mode == SERVER)
        .first()
    )
    owner = owner if owner is not None else _server_owner()
    if row is not None and row.user_id is not None:
        return row
    with db.atomic():
        existing = None
        if owner is not None:
            # The holder may already have linked a personal Deezer: that row
            # becomes the server's (one account per person and provider).
            existing = ProviderAccount.get_or_none(
                ProviderAccount.provider == "deezer", ProviderAccount.user == owner
            )
        if row is not None:
            if existing is not None and existing.id != row.id:
                if row.secret:
                    existing.secret = row.secret
                existing.mode = SERVER
                existing.save()
                ProviderGrant.delete().where(
                    ProviderGrant.provider == "deezer",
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
                provider="deezer", user=owner, label="Compte du serveur", mode=SERVER,
                status="ok", created=now(),
            )
        if grant_all:
            ProviderGrant.insert(
                provider="deezer", account=str(row.id), feature=F.ANY, subject=ALL
            ).on_conflict_ignore().execute()
    bump()
    return row


def ensure_default_server_grant() -> bool:
    """Lend the server's Deezer account to everybody, once per database.

    The account existed before the grant system on some servers (and
    ``ensure_server_account`` returned early when it already had a holder), so
    a new member could not even fetch a sound the admin had just linked. This
    is the one-time repair; a later deliberate restriction stays removed
    because the key is written only once.
    """
    from .db import ProviderAccount, ProviderGrant, db

    if _meta_get(SERVER_GRANT_KEY) is not None:
        return False
    row = (
        ProviderAccount.select()
        .where(
            (ProviderAccount.provider == "deezer")
            & (ProviderAccount.mode == SERVER)
        )
        .first()
    )
    changed = False
    with db.atomic():
        if _meta_get(SERVER_GRANT_KEY) is not None:
            return False
        if row is not None:
            ProviderGrant.insert(
                provider="deezer", account=str(row.id), feature=F.ANY, subject=ALL
            ).on_conflict_ignore().execute()
            changed = True
        _meta_set(SERVER_GRANT_KEY, "1")
    if changed:
        bump()
    return changed


def bootstrap():
    """The first run on a server: what everybody had before §15, written down
    as grants. Runs once (``acc.boot``), and never takes anything away."""
    from .db import ProviderGrant, db

    with db.atomic():
        if _meta_get(BOOT_KEY) is not None:
            return
        for pid in ANONYMOUS_DEFAULTS:
            ProviderGrant.insert(
                provider=pid, account=ANONYMOUS, feature=F.ANY, subject=ALL
            ).on_conflict_ignore().execute()
        _meta_set(BOOT_KEY, "1")
    if server_configured():
        ensure_server_account()
    bump()


def open_later_anonymous():
    """An anonymous use a release added (``LATER_ANONYMOUS``), granted to
    ``all`` once per server: what a server with no account can now answer
    (Deezer's public catalogue). Never again once written, so an admin who
    closes it keeps it closed."""
    from .db import ProviderGrant, db

    changed = False
    for pid, key in LATER_ANONYMOUS:
        if _meta_get(key) is not None:
            continue
        with db.atomic():
            if _meta_get(key) is not None:
                continue
            ProviderGrant.insert(
                provider=pid, account=ANONYMOUS, feature=F.ANY, subject=ALL
            ).on_conflict_ignore().execute()
            _meta_set(key, "1")
            changed = True
    if changed:
        bump()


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
