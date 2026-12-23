-- The equalizer presets of an account (neezer/webui/soundpresets.py). Devices
-- add the ones they hold at their next visit: nothing to fill here.
CREATE TABLE IF NOT EXISTS sound_preset (
    user_id CHAR(32) NOT NULL,
    id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    name VARCHAR(80) NOT NULL,
    at BIGINT NOT NULL,
    gone BOOLEAN NOT NULL DEFAULT FALSE,
    fav BOOLEAN NOT NULL DEFAULT FALSE,
    data TEXT NOT NULL,
    PRIMARY KEY (user_id, id),
    CONSTRAINT sound_preset_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
