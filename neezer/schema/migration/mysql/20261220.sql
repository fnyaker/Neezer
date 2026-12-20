-- Podcast markers are stored in SECONDS (the web app, the server), but the
-- native apps (desktop and Android) sent MILLISECONDS until 20261220: a marker
-- placed at 10:00 on a phone was stored as 600000. Such a row is divided by
-- 1000 (floor) ONLY when its episode has a known duration (> 0 s), the stored
-- value lies past the end of the episode (a seconds value cannot) and, once
-- divided, it lands inside the episode. Everything else stays exactly as it
-- is: an unknown duration, a marker already inside, a value that would still
-- not fit. Idempotent: a repaired row no longer lies past the end, so a replay
-- matches nothing (and _repair_skipped_migrations never replays it, see
-- DATA_MIGRATIONS in neezer/db.py).
-- DIV, not "/": here "/" is a decimal division, and storing 600.5 in an
-- INTEGER rounds it up.
UPDATE podcast_marker
   SET position = position DIV 1000
 WHERE EXISTS (
        SELECT 1 FROM podcast_episode e
         WHERE e.id = podcast_marker.episode_id
           AND e.duration > 0
           AND podcast_marker.position > e.duration
           AND podcast_marker.position DIV 1000 <= e.duration
 );
