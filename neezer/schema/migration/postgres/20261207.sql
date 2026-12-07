-- track_analysis.style holds a genre NAME, and a name is up to 48 characters
-- (genre_tag.name, a model's labels) or 64 (a file's own genre tag): at 24 the
-- analysis of such a title was refused ("value too long for type character
-- varying(24)"). Widening is idempotent, and rewrites nothing.
ALTER TABLE track_analysis ALTER COLUMN style TYPE VARCHAR(64);
