-- « Appareils » : the players of an account (id, chosen name), so its owner can
-- take control of one from another with no link. « Diffuser » : a link that makes
-- a player of whatever opens it. Idempotent: only what is missing is created.
CREATE TABLE IF NOT EXISTS player_device (
    id VARCHAR(64) PRIMARY KEY,
    user_id CHAR(32) NOT NULL,
    device VARCHAR(40) NOT NULL,
    name VARCHAR(64),
    label VARCHAR(64) NOT NULL,
    kind VARCHAR(8) NOT NULL,
    seen DATETIME NOT NULL,
    INDEX index_player_device_user_id_fk (user_id),
    CONSTRAINT player_device_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS cast_link (
    id VARCHAR(24) PRIMARY KEY,
    user_id CHAR(32) NOT NULL,
    name VARCHAR(64),
    view VARCHAR(12) NOT NULL,
    quality VARCHAR(12) NOT NULL,
    created DATETIME NOT NULL,
    expires DATETIME,
    revoked DATETIME,
    last_used DATETIME,
    INDEX index_cast_link_user_id_fk (user_id),
    CONSTRAINT cast_link_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
