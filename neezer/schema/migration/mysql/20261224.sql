-- Where each person stopped in each playlist (neezer/webui/playlist_marks.py).
-- Strictly additive and idempotent (replayed by _repair_skipped_migrations).
-- The foreign keys are table-level CONSTRAINTs: MySQL silently drops the inline
-- `REFERENCES` form inside a column list (see 20261122).
CREATE TABLE IF NOT EXISTS playlist_mark (
    user_id CHAR(32) NOT NULL,
    playlist_id CHAR(32) NOT NULL,
    track_id CHAR(32),
    place INTEGER NOT NULL DEFAULT 0,
    position INTEGER NOT NULL DEFAULT 0,
    updated DATETIME NOT NULL,
    CONSTRAINT playlist_mark_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE,
    CONSTRAINT playlist_mark_playlist_fk FOREIGN KEY (playlist_id) REFERENCES playlist(id) ON DELETE CASCADE,
    CONSTRAINT playlist_mark_track_fk FOREIGN KEY (track_id) REFERENCES track(id) ON DELETE SET NULL,
    PRIMARY KEY (user_id, playlist_id),
    INDEX index_playlist_mark_playlist_id_fk (playlist_id),
    INDEX index_playlist_mark_track_id_fk (track_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
