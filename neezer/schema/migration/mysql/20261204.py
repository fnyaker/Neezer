# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Close artists from the open services (neezer/openartists.py): who listed
each link (``artist_link.source``) and the names looked up (``artist_match``).
Strictly additive, idempotent."""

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
                "AND table_name = 'artist_link' AND column_name = 'source'"
            )
            if not c.fetchone()[0]:
                c.execute("ALTER TABLE artist_link ADD COLUMN source VARCHAR(16)")
            c.execute(
                "CREATE TABLE IF NOT EXISTS artist_match ("
                " kind VARCHAR(16) NOT NULL,"
                " name_key VARCHAR(191) NOT NULL,"
                " value VARCHAR(128),"
                " fans INTEGER,"
                " checked DATETIME NOT NULL,"
                " PRIMARY KEY (kind, name_key)"
                ") DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci"
            )
        conn.commit()
    finally:
        conn.close()
