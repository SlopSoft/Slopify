-- An empty override inherits the release credit, including future album edits.
ALTER TABLE tracks ADD COLUMN track_artists text[] NOT NULL DEFAULT '{}';
ALTER TABLE media_imports ADD COLUMN track_artists text[] NOT NULL DEFAULT '{}';

CREATE OR REPLACE VIEW library_songs AS
SELECT t.id, jsonb_build_object('id', t.id, 'title', t.title, 'track_number', t.track_number,
    'artists', t.track_artists, 'album', a.album) AS song
FROM tracks t JOIN library_albums a ON a.id=t.album_id;
