ALTER TABLE youtube_imports RENAME TO media_imports;
ALTER TABLE media_imports RENAME COLUMN video_id TO import_key;
ALTER TABLE media_imports DROP CONSTRAINT youtube_imports_video_id_check,
    ADD CONSTRAINT valid_import_key CHECK (
        import_key ~ '^[A-Za-z0-9_-]{11}$' OR
        (yandex_audio AND import_key ~ '^yandex:[0-9]{1,32}-[0-9]{1,32}$'
         AND split_part(import_key, '-', 1) = 'yandex:' || yandex_id)
    );

ALTER VIEW unlinked_youtube_imports RENAME TO unlinked_media_imports;
ALTER VIEW unlinked_media_imports RENAME COLUMN video_id TO import_key;
