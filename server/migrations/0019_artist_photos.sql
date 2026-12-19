CREATE TABLE artist_photos (
    artist_id bigint PRIMARY KEY REFERENCES artists ON DELETE CASCADE,
    jpeg bytea CHECK (octet_length(jpeg) BETWEEN 3 AND 524288),
    checked_at timestamptz NOT NULL DEFAULT now()
);
