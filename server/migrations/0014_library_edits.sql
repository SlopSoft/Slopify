ALTER TABLE albums ADD COLUMN revision bigint NOT NULL DEFAULT 0;

CREATE OR REPLACE VIEW library_albums AS
SELECT a.id, jsonb_build_object('id', a.id, 'title', a.title, 'artist', a.artist_credit,
    'artists', ARRAY(SELECT r.name FROM album_artists ar JOIN artists r ON r.id = ar.artist_id
                     WHERE ar.album_id = a.id ORDER BY ar.position),
    'release_year', a.release_year, 'has_cover', a.cover_path IS NOT NULL,
    'revision', a.revision) AS album
FROM albums a;

-- A pending row survives a crash until the new catalog paths are committed.
CREATE TABLE pending_library_edit (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    stage text NOT NULL,
    originals text[] NOT NULL,
    replacements text[] NOT NULL
);
