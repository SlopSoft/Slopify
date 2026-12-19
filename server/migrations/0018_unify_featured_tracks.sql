-- Repair only unedited releases with a shared external album ID and one
-- existing artist list common to every track. Keep file paths and track IDs.
WITH credits AS (
    SELECT t.id, t.album_id, t.track_number, a.title, a.release_year, i.artists,
           split_part(i.import_key, '-', 2) AS release_id,
           count(*) OVER (PARTITION BY t.album_id, split_part(i.import_key, '-', 2)) AS import_count,
           (SELECT count(*) FROM tracks all_tracks WHERE all_tracks.album_id=t.album_id) AS album_size,
           a.revision=0 AND cardinality(i.artists)>0 AND i.album=a.title
             AND i.release_year=a.release_year AND i.artist=a.artist_credit AS unchanged
    FROM tracks t JOIN albums a ON a.id=t.album_id
    JOIN track_sources s ON s.track_id=t.id AND s.provider='yandex_music' AND s.is_metadata
    JOIN media_imports i ON i.yandex_id=s.external_id
    WHERE i.import_key LIKE 'yandex:%'
), releases AS (
    SELECT release_id FROM credits GROUP BY release_id
    HAVING bool_and(unchanged AND import_count=album_size)
       AND count(DISTINCT album_id)>1 AND count(DISTINCT (title,release_year))=1
       AND count(*)=count(DISTINCT track_number)
), owners AS (
    SELECT c.release_id, min(c.album_id) AS album_id
    FROM credits c JOIN releases USING (release_id)
    WHERE NOT EXISTS (SELECT FROM credits other WHERE other.release_id=c.release_id
                      AND NOT (c.artists <@ other.artists))
    GROUP BY c.release_id HAVING count(DISTINCT c.album_id)=1
)
UPDATE tracks t SET album_id=o.album_id, track_artists=c.artists
FROM credits c JOIN owners o USING (release_id)
WHERE t.id=c.id AND t.album_id<>o.album_id;
