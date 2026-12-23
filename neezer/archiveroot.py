# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Where this server keeps its music, whichever sources it has.

The folder is the server's own, not a provider's: an upload, a YouTube title and
a Deezer FLAC all land in it. It used to exist only where ``[deezer]`` named it,
so a server without a Deezer account had no archive, and every first play and
every like was refused.

``settle`` decides once, at start, and every reader keeps reading
``config["DEEZER"]["archive_dir"]`` (its historical key). First found wins:

1. ``[base] archive_dir`` (``NEEZER_ARCHIVE_DIR`` in the image);
2. ``[deezer] archive_dir`` (every configuration written before);
3. the archive folder the database already knows, when it is still there: a
   configuration that lost its ``[deezer]`` section keeps its archive in place;
4. ``NEEZER_DEFAULT_ARCHIVE_DIR`` (the image sets its volume), else ``archive``
   beside a SQLite database, else ``~/.local/share/neezer/archive``.

Nothing is ever moved: a row's file is wherever its ``path`` says.
"""

import logging
import os

from urllib.parse import urlparse

logger = logging.getLogger(__name__)

DEFAULT_ENV = "NEEZER_DEFAULT_ARCHIVE_DIR"
FOLDER = "archive"


def configured(base, deezer):
    """The folder the configuration names, or None."""
    for section in (base, deezer):
        value = (section or {}).get("archive_dir")
        if value:
            return str(value)
    return None


def _known():
    """The archive root already in the database whose folder still exists."""
    from .db import Folder
    from .deezer.library import DEEZER_ROOT_NAME

    query = (
        Folder.select(Folder.path)
        .where((Folder.root == True) & (Folder.name == DEEZER_ROOT_NAME))  # noqa: E712
        .order_by(Folder.created.desc())
    )
    return next((row.path for row in query if os.path.isdir(row.path)), None)


def _default(database_uri):
    given = os.environ.get(DEFAULT_ENV)
    if given:
        return given
    uri = urlparse(str(database_uri or ""))
    # "sqlite:////var/x.db" is absolute, "sqlite:///x.db" relative (peewee).
    path = uri.path[1:] if uri.scheme.startswith("sqlite") else ""
    if path and not path.startswith(":memory:"):
        return os.path.join(os.path.dirname(os.path.abspath(path)), FOLDER)
    home = os.environ.get("XDG_DATA_HOME") or os.path.expanduser("~/.local/share")
    return os.path.join(home, "neezer", FOLDER)


def resolve(base, deezer, *, guess=True, create=False):
    """The archive folder, or None. ``guess`` False reads the configuration
    alone (tests, which say what they want). ``create`` is the server's: a
    command run by another user must not leave a folder the server cannot
    write to."""
    explicit = configured(base, deezer)
    if explicit or not guess:
        return explicit
    try:
        known = _known()
    except Exception:
        logger.warning("could not look for an existing archive folder", exc_info=True)
        known = None
    if known:
        return known
    root = _default((base or {}).get("database_uri"))
    if not create:
        return root
    try:
        os.makedirs(root, exist_ok=True)
        usable = os.access(root, os.W_OK | os.X_OK)
    except OSError:
        usable = False
    if not usable:
        logger.warning(
            "No archive folder: %s cannot be written. Set archive_dir in [base]; "
            "until then nothing can be played for the first time or uploaded.", root,
        )
        return None
    logger.info("Archive folder: %s (set archive_dir in [base] to choose another)", root)
    return root


def settle(config, *, guess=True, create=False):
    """Write the answer into ``config`` (a Flask config or a configuration
    object). The section is replaced, never edited: a section no file mentions
    is the class's own dict, shared by every configuration of the process."""
    mapping = hasattr(config, "keys")
    base = config.get("BASE") if mapping else config.BASE
    deezer = config.get("DEEZER") if mapping else config.DEEZER
    section = dict(deezer or {}, archive_dir=resolve(base, deezer, guess=guess, create=create))
    if mapping:
        config["DEEZER"] = section
    else:
        config.DEEZER = section
    return section["archive_dir"]


def of(app):
    """The settled folder of a running application, or None."""
    return (app.config.get("DEEZER") or {}).get("archive_dir")
