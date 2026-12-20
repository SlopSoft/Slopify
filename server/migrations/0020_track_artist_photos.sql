-- Give existing and future guests stable IDs without changing album credits.
INSERT INTO artists(name)
SELECT DISTINCT unnest(track_artists) FROM tracks ORDER BY 1
ON CONFLICT DO NOTHING;

CREATE FUNCTION index_track_artists() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO artists(name) SELECT DISTINCT unnest(NEW.track_artists) ORDER BY 1
    ON CONFLICT DO NOTHING;
    RETURN NEW;
END;
$$;

CREATE TRIGGER index_track_artists AFTER INSERT OR UPDATE OF track_artists ON tracks
FOR EACH ROW WHEN (cardinality(NEW.track_artists) > 0) EXECUTE FUNCTION index_track_artists();

CREATE VIEW track_credits AS
SELECT t.id AS track_id, t.album_id, ar.artist_id
FROM tracks t JOIN album_artists ar ON ar.album_id=t.album_id
UNION ALL
SELECT t.id, t.album_id, r.id
FROM tracks t CROSS JOIN LATERAL unnest(t.track_artists) AS n(name)
JOIN artists r USING (name);
