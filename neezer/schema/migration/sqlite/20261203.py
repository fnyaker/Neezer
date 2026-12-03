# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""How many fans the provider counts for each close artist (``artist_link.fans``):
the Flow's "Aventure" looks for the little-known ones. Strictly additive,
idempotent."""

import sqlite3


def apply(args):
    file = args.pop("database")
    with sqlite3.connect(file, **args) as conn:
        c = conn.cursor()
        c.execute("PRAGMA table_info(artist_link)")
        if "fans" not in {row[1] for row in c.fetchall()}:
            c.execute("ALTER TABLE artist_link ADD COLUMN fans INTEGER")
        conn.commit()
