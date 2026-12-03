# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Close artists from the open services (neezer/openartists.py): who listed
each link (``artist_link.source``) and the names looked up (``artist_match``).
Strictly additive, idempotent."""

import sqlite3


def apply(args):
    file = args.pop("database")
    with sqlite3.connect(file, **args) as conn:
        c = conn.cursor()
        c.execute("PRAGMA table_info(artist_link)")
        if "source" not in {row[1] for row in c.fetchall()}:
            c.execute("ALTER TABLE artist_link ADD COLUMN source VARCHAR(16)")
        c.execute(
            "CREATE TABLE IF NOT EXISTS artist_match ("
            " kind VARCHAR(16) NOT NULL,"
            " name_key VARCHAR(191) NOT NULL,"
            " value VARCHAR(128),"
            " fans INTEGER,"
            " checked DATETIME NOT NULL,"
            " PRIMARY KEY (kind, name_key))"
        )
        conn.commit()
