-- Close artists from the open services (neezer/openartists.py): who listed
-- each link (artist_link.source) and the names looked up (artist_match).
-- Strictly additive.
ALTER TABLE artist_link ADD COLUMN IF NOT EXISTS source VARCHAR(16);
CREATE TABLE IF NOT EXISTS artist_match (
    kind VARCHAR(16) NOT NULL,
    name_key VARCHAR(191) NOT NULL,
    value VARCHAR(128),
    fans INTEGER,
    checked TIMESTAMP NOT NULL,
    PRIMARY KEY (kind, name_key)
);
