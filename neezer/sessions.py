# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Ending ONE web session on the server.

A session is a signed cookie: clearing it in the browser that logs out leaves
every copy of it valid until it expires. ``User.session_epoch`` ends all the
sessions of an account at once (a new password, a role change), which is not
what logging out of one device means. So each session carries an id (``sid``),
and logging out writes that id down until no cookie bearing it can still be
within its lifetime.

The id is asked for in the very statement that reads the account, so a request
costs no more than before and every worker process sees a logout at once. The
ended ids are ``Meta`` rows: nothing to migrate.
"""

import hashlib
import logging
import secrets
import time

from peewee import fn

from .db import Meta, User

logger = logging.getLogger(__name__)

SID = "sid"
PREFIX = "logout:"
#: Longer than the longest ``session_lifetime_days`` (31) a cookie may have.
KEEP = 32 * 24 * 3600


def start(session):
    """Give a session just opened an id of its own."""
    session[SID] = secrets.token_hex(12)


def sid_of(session):
    """The session's id. One opened before sessions had an id is known by the
    account and device it is bound to (``here``), which its copies carry too;
    None when it has neither."""
    sid = session.get(SID)
    if sid:
        return sid
    if session.get("uid") and session.get("here"):
        text = f"{session['uid']}\0{session.get('epoch', 0)}\0{session['here']}"
        return hashlib.sha256(text.encode()).hexdigest()[:24]
    return None


def keep(session):
    """Called on a session just found valid: an older one gets its id now."""
    if not session.get(SID):
        session[SID] = sid_of(session) or secrets.token_hex(12)


def user_of(session, uid):
    """The account of the session, or None when that session was logged out.
    One statement. Raises like ``User[uid]``."""
    sid = sid_of(session)
    if sid is None:
        return User[uid]
    ended = fn.EXISTS(Meta.select(Meta.key).where(Meta.key == PREFIX + sid))
    user = User.select(User, ended.alias("session_ended")).where(User.id == uid).get()
    return None if user.session_ended else user


def ended(sid) -> bool:
    return bool(sid) and Meta.select().where(Meta.key == PREFIX + sid).exists()


def end(session):
    """Refuse this session from now on, whoever holds a copy of its cookie. The
    caller clears it; a database that does not answer never prevents that."""
    sid = sid_of(session)
    if sid is None:
        return
    at = int(time.time())
    try:
        # Ten digits until 2286: the text order is the order of the dates.
        Meta.delete().where(Meta.key.startswith(PREFIX) & (Meta.value < str(at))).execute()
        Meta.insert(key=PREFIX + sid, value=str(at + KEEP)).on_conflict_ignore().execute()
    except Exception:
        logger.warning("could not end a session on the server", exc_info=True)
