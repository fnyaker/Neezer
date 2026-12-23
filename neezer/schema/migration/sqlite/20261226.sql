-- The equalizer presets of an account (neezer/webui/soundpresets.py). Devices
-- add the ones they hold at their next visit: nothing to fill here.
CREATE TABLE IF NOT EXISTS sound_preset (
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    id VARCHAR(40) NOT NULL,
    name VARCHAR(80) NOT NULL,
    at BIGINT NOT NULL,
    gone BOOLEAN NOT NULL DEFAULT FALSE,
    fav BOOLEAN NOT NULL DEFAULT FALSE,
    data TEXT NOT NULL,
    PRIMARY KEY (user_id, id)
);
