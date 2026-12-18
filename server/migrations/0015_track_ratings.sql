CREATE TABLE track_ratings (
    account_id bigint NOT NULL REFERENCES accounts ON DELETE CASCADE,
    track_id bigint NOT NULL REFERENCES tracks ON DELETE CASCADE,
    liked boolean NOT NULL,
    rated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, track_id)
);
CREATE INDEX track_ratings_track ON track_ratings(track_id);
