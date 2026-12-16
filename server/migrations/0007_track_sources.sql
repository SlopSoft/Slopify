CREATE TABLE track_sources (
    provider text NOT NULL CHECK (provider ~ '^[a-z][a-z0-9_]*$'),
    external_id text NOT NULL CHECK (btrim(external_id) <> ''),
    track_id bigint NOT NULL REFERENCES tracks ON DELETE CASCADE,
    is_audio boolean NOT NULL DEFAULT false,
    is_metadata boolean NOT NULL DEFAULT false,
    PRIMARY KEY (provider, external_id)
);
CREATE INDEX track_sources_track ON track_sources(track_id);
CREATE UNIQUE INDEX track_sources_audio ON track_sources(track_id) WHERE is_audio;
CREATE UNIQUE INDEX track_sources_metadata ON track_sources(track_id) WHERE is_metadata;

-- Also used after startup scans if publication was interrupted before indexing.
CREATE VIEW unlinked_youtube_imports AS
SELECT t.id AS track_id, y.video_id
FROM youtube_imports y
JOIN tracks t ON t.audio_path = '/downloads/' || y.artist || '/[' ||
    lpad(y.release_year::text, 4, '0') || '] ' || y.title || '/[01] ' || y.title || '.mp3'
WHERE NOT EXISTS (SELECT 1 FROM track_sources s WHERE s.track_id = t.id)
  AND NOT EXISTS (SELECT 1 FROM track_sources s
                  WHERE s.provider = 'youtube' AND s.external_id = y.video_id);

INSERT INTO track_sources (track_id, provider, external_id, is_audio, is_metadata)
SELECT track_id, 'youtube', video_id, true, true FROM unlinked_youtube_imports;
