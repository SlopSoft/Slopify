-- Keep the existing video IDs and track references when consolidating providers.
UPDATE track_sources AS old SET provider = 'youtube_music'
WHERE old.provider = 'youtube'
  AND NOT EXISTS (SELECT FROM track_sources current_source
                  WHERE current_source.provider = 'youtube_music'
                    AND current_source.external_id = old.external_id);

CREATE OR REPLACE VIEW unlinked_media_imports AS
SELECT t.id AS track_id, y.import_key, y.yandex_id
FROM media_imports y
JOIN tracks t ON t.audio_path = '/downloads/' || y.artist || '/[' ||
    lpad(y.release_year::text, 4, '0') || '] ' || y.album || '/[' ||
    to_char(y.track_number, 'FM99900') || '] ' || y.title || '.mp3'
WHERE NOT EXISTS (SELECT 1 FROM track_sources s WHERE s.track_id = t.id)
  AND NOT EXISTS (SELECT 1 FROM track_sources s
                  WHERE (s.provider = 'youtube_music' AND s.external_id = y.import_key)
                     OR (s.provider = 'yandex_music' AND s.external_id = y.yandex_id));
