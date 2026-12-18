CREATE TABLE track_lyrics (
    track_id bigint PRIMARY KEY REFERENCES tracks ON DELETE CASCADE,
    artist text NOT NULL,
    title text NOT NULL,
    album text NOT NULL,
    lyrics jsonb NOT NULL,
    fetched_at timestamptz NOT NULL DEFAULT now()
);
