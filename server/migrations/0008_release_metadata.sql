DROP VIEW unlinked_youtube_imports;
ALTER TABLE youtube_imports
    DROP CONSTRAINT youtube_imports_artist_release_year_title_key,
    ADD COLUMN album text,
    ADD COLUMN track_number smallint NOT NULL DEFAULT 1 CHECK (track_number > 0),
    ADD COLUMN yandex_id text UNIQUE CHECK (yandex_id ~ '^[0-9]+$');

UPDATE youtube_imports SET album = title;
ALTER TABLE youtube_imports
    ALTER COLUMN album SET NOT NULL,
    ADD UNIQUE (artist, release_year, album, track_number);

CREATE VIEW unlinked_youtube_imports AS
SELECT t.id AS track_id, y.video_id, y.yandex_id
FROM youtube_imports y
JOIN tracks t ON t.audio_path = '/downloads/' || y.artist || '/[' ||
    lpad(y.release_year::text, 4, '0') || '] ' || y.album || '/[' ||
    to_char(y.track_number, 'FM99900') || '] ' || y.title || '.mp3'
WHERE NOT EXISTS (SELECT 1 FROM track_sources s WHERE s.track_id = t.id)
  AND NOT EXISTS (SELECT 1 FROM track_sources s
                  WHERE (s.provider = 'youtube' AND s.external_id = y.video_id)
                     OR (s.provider = 'yandex_music' AND s.external_id = y.yandex_id));
