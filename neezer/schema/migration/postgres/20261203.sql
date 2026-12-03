-- How many fans the provider counts for each close artist (artist_link.fans):
-- the Flow's "Aventure" looks for the little-known ones. Strictly additive.
ALTER TABLE artist_link ADD COLUMN IF NOT EXISTS fans INTEGER;
