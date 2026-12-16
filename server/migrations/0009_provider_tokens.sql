CREATE TABLE provider_tokens (
    account_id bigint NOT NULL REFERENCES accounts ON DELETE CASCADE,
    provider text NOT NULL CHECK (provider <> ''),
    encrypted_token bytea NOT NULL CHECK (octet_length(encrypted_token) BETWEEN 17 AND 65536),
    nonce bytea NOT NULL CHECK (octet_length(nonce) = 12),
    key_version integer NOT NULL CHECK (key_version > 0),
    expires_at timestamptz,
    PRIMARY KEY (account_id, provider),
    UNIQUE (key_version, nonce)
);
