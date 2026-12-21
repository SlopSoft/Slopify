ALTER TABLE sessions
    ADD COLUMN quick_login_hash bytea,
    ADD COLUMN quick_login_until timestamptz;

CREATE UNIQUE INDEX sessions_quick_login ON sessions (quick_login_hash)
    WHERE quick_login_hash IS NOT NULL;
