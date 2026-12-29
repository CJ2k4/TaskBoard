-- Refresh tokens, so a sign-out (or a stolen copy being spotted) can end a session. The token
-- itself is random and only its SHA-256 is kept. One sign-in is one family: each refresh swaps
-- the token for a new one in the same family, and ending a session revokes the whole family.
CREATE TABLE refresh_token (
    id          uuid PRIMARY KEY,
    user_id     uuid NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    family_id   uuid NOT NULL,
    token_hash  bytea NOT NULL UNIQUE,
    created_at  timestamptz NOT NULL,
    expires_at  timestamptz NOT NULL,
    revoked_at  timestamptz,
    -- Set when the token was swapped by a refresh, null when it was revoked: tells a refresh
    -- race (allowed briefly) from a reuse after sign-out or theft.
    replaced_by uuid
);

CREATE INDEX idx_refresh_token_family ON refresh_token (family_id);
