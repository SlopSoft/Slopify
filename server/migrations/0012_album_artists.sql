-- Keep the directory label separate from individual artist identities.
ALTER TABLE media_imports ADD COLUMN artists text[] NOT NULL DEFAULT '{}';
ALTER TABLE albums ADD COLUMN artist_credit text;
UPDATE albums a SET artist_credit = r.name FROM artists r WHERE r.id = a.artist_id;
ALTER TABLE albums ALTER COLUMN artist_credit SET NOT NULL,
    ADD UNIQUE (artist_credit, release_year, title);

CREATE TABLE album_artists (
    album_id bigint NOT NULL REFERENCES albums ON DELETE CASCADE,
    artist_id bigint NOT NULL REFERENCES artists,
    position integer NOT NULL,
    PRIMARY KEY (album_id, artist_id),
    UNIQUE (album_id, position)
);
CREATE INDEX album_artists_artist ON album_artists (artist_id);

INSERT INTO album_artists(album_id, artist_id, position)
SELECT id, artist_id, 1 FROM albums;

CREATE FUNCTION index_album_artists(release_id bigint, names text[]) RETURNS void
LANGUAGE SQL AS $$
    INSERT INTO artists(name) SELECT DISTINCT unnest(names) ORDER BY 1
    ON CONFLICT DO NOTHING;

    INSERT INTO album_artists(album_id, artist_id, position)
    SELECT release_id, r.id, min(n.pos)
    FROM unnest(names) WITH ORDINALITY AS n(name, pos) JOIN artists r USING (name)
    GROUP BY r.id;
$$;

-- Also used after startup recovers files published before indexing completed.
CREATE VIEW missing_album_artists AS
SELECT a.id, COALESCE((
    SELECT i.artists FROM media_imports i
    WHERE i.artist = a.artist_credit AND i.album = a.title AND i.release_year = a.release_year
      AND cardinality(i.artists) > 0
    ORDER BY i.track_number LIMIT 1
), ARRAY[a.artist_credit]) AS names
FROM albums a WHERE NOT EXISTS (SELECT FROM album_artists WHERE album_id = a.id);

CREATE VIEW library_albums AS
SELECT a.id, jsonb_build_object('id', a.id, 'title', a.title, 'artist', a.artist_credit,
    'artists', ARRAY(SELECT r.name FROM album_artists ar JOIN artists r ON r.id = ar.artist_id
                     WHERE ar.album_id = a.id ORDER BY ar.position),
    'release_year', a.release_year, 'has_cover', a.cover_path IS NOT NULL) AS album
FROM albums a;

CREATE OR REPLACE VIEW library_songs AS
SELECT t.id, jsonb_build_object('id', t.id, 'title', t.title, 'track_number', t.track_number,
    'album', a.album) AS song FROM tracks t JOIN library_albums a ON a.id=t.album_id;

ALTER TABLE albums DROP COLUMN artist_id;
