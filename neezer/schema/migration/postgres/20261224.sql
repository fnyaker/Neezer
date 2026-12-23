-- Where each person stopped in each playlist (neezer/webui/playlist_marks.py).
-- Strictly additive and idempotent (replayed by _repair_skipped_migrations).
CREATE TABLE IF NOT EXISTS playlist_mark (
    user_id UUID NOT NULL REFERENCES "user" ON DELETE CASCADE,
    playlist_id UUID NOT NULL REFERENCES playlist ON DELETE CASCADE,
    track_id UUID REFERENCES track ON DELETE SET NULL,
    place INTEGER NOT NULL DEFAULT 0,
    position INTEGER NOT NULL DEFAULT 0,
    updated TIMESTAMP NOT NULL,
    PRIMARY KEY (user_id, playlist_id)
);
CREATE INDEX IF NOT EXISTS index_playlist_mark_playlist_id_fk ON playlist_mark(playlist_id);
CREATE INDEX IF NOT EXISTS index_playlist_mark_track_id_fk ON playlist_mark(track_id);
