ALTER TABLE youtube_imports
    ADD COLUMN yandex_audio boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT yandex_audio_requires_track CHECK (NOT yandex_audio OR yandex_id IS NOT NULL);
