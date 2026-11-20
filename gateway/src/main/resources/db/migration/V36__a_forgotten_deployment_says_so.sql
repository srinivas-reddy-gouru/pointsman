-- Two diagnostics, both about a failure being visible BEFORE it happens.
--
-- rotated_to: set on the OLD key when a rotation issues its successor. The rotation window
-- (rotated_to set, expires_at ahead) is what the auth filter turns into a response-header
-- warning with the time remaining - the one surface that reaches the deployment nobody
-- remembers. Distinct from a user-set expiry, which warns nobody because nobody forgot it.
ALTER TABLE api_keys ADD COLUMN rotated_to UUID;

-- pepper_fingerprint: a one-way SHA-256 of the key-hash pepper, stored at FIRST use. A changed
-- pepper otherwise produces a silent mass refusal (every key fails to verify, nothing points at
-- the cause); with the fingerprint, startup refuses and NAMES the property instead. The
-- fingerprint reveals nothing of the pepper. Single row by construction.
CREATE TABLE pepper_fingerprint (
    id          INTEGER PRIMARY KEY CHECK (id = 1),
    fingerprint TEXT NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
