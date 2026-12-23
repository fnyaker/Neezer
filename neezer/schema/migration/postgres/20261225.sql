-- « Appareils » : the players of an account (id, chosen name), so its owner can
-- take control of one from another with no link. « Diffuser » : a link that makes
-- a player of whatever opens it. Idempotent: only what is missing is created.
CREATE TABLE IF NOT EXISTS player_device (
    id VARCHAR(64) PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES "user" ON DELETE CASCADE,
    device VARCHAR(40) NOT NULL,
    name VARCHAR(64),
    label VARCHAR(64) NOT NULL,
    kind VARCHAR(8) NOT NULL,
    seen TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS index_player_device_user_id_fk ON player_device(user_id);

CREATE TABLE IF NOT EXISTS cast_link (
    id VARCHAR(24) PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES "user" ON DELETE CASCADE,
    name VARCHAR(64),
    view VARCHAR(12) NOT NULL,
    quality VARCHAR(12) NOT NULL,
    created TIMESTAMP NOT NULL,
    expires TIMESTAMP,
    revoked TIMESTAMP,
    last_used TIMESTAMP
);
CREATE INDEX IF NOT EXISTS index_cast_link_user_id_fk ON cast_link(user_id);
