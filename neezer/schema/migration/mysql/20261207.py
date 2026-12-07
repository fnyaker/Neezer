# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Four repairs that only this engine needs in full.

* ``genre_model.weights`` / ``metrics`` / ``labels`` were ``TEXT``: 65 535 bytes,
  when the smallest model the studio saves is ~130 KB of base64 (error 1406, or
  a silently truncated model outside strict mode).
* ``track_analysis.style`` holds a genre name of up to 64 characters and was 24.
* The uploads that were there before 20260730 never got their owner: that
  migration compared the path (``Uploads/<id with dashes>/``) with ``user.id``
  as stored (32 digits, no dash).
* Seven foreign keys were written inside the column list, which MySQL parses and
  keeps nothing of (the fault 20261122 repaired for ``playlist_share``), and
  ``user_group_member`` had the same form in 20261025.

Idempotent: a column is changed only while it still has the old type, the
backfill only fills a row with no owner, and a constraint is added only when
``information_schema`` does not list it. The orphans go first: they are what
makes ``ADD CONSTRAINT`` fail (error 1452). A constraint that cannot be added
(an old database whose key columns differ in type or collation) is LOGGED and
left out: the application deletes those rows itself (``Folder.delete_hierarchy``),
and a server must boot.
"""

import logging

try:
    import MySQLdb as provider
except ImportError:
    import pymysql as provider

logger = logging.getLogger(__name__)

# (table, column, the data_type it must no longer be, the new definition)
WIDER = (
    ("genre_model", "labels", "text", "MEDIUMTEXT NOT NULL"),
    ("genre_model", "weights", "text", "LONGTEXT NOT NULL"),
    ("genre_model", "metrics", "text", "LONGTEXT"),
)

STYLE_LENGTH = 64

OWNER_BACKFILL = (
    "UPDATE track JOIN `user` u ON track.path LIKE CONCAT('%/Uploads/',"
    " CONCAT_WS('-', SUBSTRING(u.id, 1, 8), SUBSTRING(u.id, 9, 4),"
    " SUBSTRING(u.id, 13, 4), SUBSTRING(u.id, 17, 4), SUBSTRING(u.id, 21)), '/%')"
    " SET track.owner_id = u.id WHERE track.owner_id IS NULL"
)

# (table, column, parent, constraint name, column may be NULL)
FOREIGN_KEYS = (
    ("remote_link", "user_id", "user", "remote_link_user_fk", False),
    ("service_link", "user_id", "user", "service_link_user_fk", False),
    ("track_neighbor", "track_id", "track", "track_neighbor_track_fk", False),
    ("track_neighbor", "neighbor_id", "track", "track_neighbor_neighbor_fk", False),
    ("track_enrichment", "track_id", "track", "track_enrichment_track_fk", False),
    ("track_source", "track_id", "track", "track_source_track_fk", False),
    ("provider_account", "user_id", "user", "provider_account_user_fk", True),
    ("user_group_member", "group_id", "user_group", "user_group_member_group_fk", False),
    ("user_group_member", "user_id", "user", "user_group_member_user_fk", False),
)


def _column(cursor, table, column):
    """``(data_type, character_maximum_length)`` of a column, or None."""
    cursor.execute(
        "SELECT data_type, character_maximum_length FROM information_schema.columns"
        " WHERE table_schema = DATABASE() AND table_name = %s AND column_name = %s",
        (table, column),
    )
    return cursor.fetchone()


def _has_constraint(cursor, table, name):
    cursor.execute(
        "SELECT COUNT(*) FROM information_schema.table_constraints"
        " WHERE table_schema = DATABASE() AND table_name = %s"
        " AND constraint_name = %s",
        (table, name),
    )
    return bool(cursor.fetchone()[0])


def _foreign_key(cursor, table, column, parent, name, nullable):
    if _has_constraint(cursor, table, name):
        return
    orphan = "`%s` NOT IN (SELECT id FROM `%s`)" % (column, parent)  # nosec B608 - table, column and parent come from FOREIGN_KEYS, this module's own literals
    if nullable:
        orphan = "`%s` IS NOT NULL AND %s" % (column, orphan)
    cursor.execute("DELETE FROM `%s` WHERE %s" % (table, orphan))  # nosec B608 - table, column and parent come from FOREIGN_KEYS, this module's own literals
    cursor.execute(
        "ALTER TABLE `%s` ADD CONSTRAINT %s FOREIGN KEY (`%s`)"
        " REFERENCES `%s`(id) ON DELETE CASCADE" % (table, name, column, parent)
    )


def apply(args):
    conn = provider.connect(**args)
    try:
        with conn.cursor() as c:
            for table, column, old, ddl in WIDER:
                found = _column(c, table, column)
                if found is not None and str(found[0]).lower() == old:
                    c.execute("ALTER TABLE `%s` MODIFY `%s` %s" % (table, column, ddl))
            found = _column(c, "track_analysis", "style")
            if found is not None and int(found[1] or 0) < STYLE_LENGTH:
                c.execute(
                    "ALTER TABLE track_analysis MODIFY style VARCHAR(%d)" % STYLE_LENGTH
                )
            c.execute(OWNER_BACKFILL)
            conn.commit()
            for table, column, parent, name, nullable in FOREIGN_KEYS:
                try:
                    _foreign_key(c, table, column, parent, name, nullable)
                    conn.commit()
                except Exception:
                    logger.warning(
                        "foreign key %s could not be added to %s", name, table,
                        exc_info=True,
                    )
                    conn.rollback()
        conn.commit()
    finally:
        conn.close()
