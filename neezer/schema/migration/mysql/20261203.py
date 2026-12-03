# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""How many fans the provider counts for each close artist (``artist_link.fans``):
the Flow's "Aventure" looks for the little-known ones. Strictly additive,
idempotent."""

try:
    import MySQLdb as provider
except ImportError:
    import pymysql as provider


def apply(args):
    conn = provider.connect(**args)
    try:
        with conn.cursor() as c:
            c.execute(
                "SELECT COUNT(*) FROM information_schema.columns "
                "WHERE table_schema = DATABASE() "
                "AND table_name = 'artist_link' AND column_name = 'fans'"
            )
            if not c.fetchone()[0]:
                c.execute("ALTER TABLE artist_link ADD COLUMN fans INTEGER")
        conn.commit()
    finally:
        conn.close()
