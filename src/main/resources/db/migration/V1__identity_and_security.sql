CREATE TABLE user_accounts (
    id uuid PRIMARY KEY,
    phone text NOT NULL UNIQUE CHECK (phone ~ '^[+][1-9][0-9]{1,14}$'),
    display_name text NOT NULL CHECK (char_length(display_name) BETWEEN 1 AND 80),
    password_hash text NOT NULL,
    created_at timestamptz NOT NULL
);

CREATE TABLE phone_verification_challenges (
    id uuid PRIMARY KEY,
    phone text NOT NULL,
    display_name text NOT NULL,
    password_hash text NOT NULL,
    code_hash bytea NOT NULL CHECK (octet_length(code_hash) = 32),
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at > created_at),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 5),
    consumed_at timestamptz,
    activated_user_id uuid REFERENCES user_accounts (id),
    CHECK (activated_user_id IS NULL OR consumed_at IS NOT NULL)
);

CREATE INDEX phone_verification_challenges_expiry_idx ON phone_verification_challenges (expires_at);

CREATE TABLE auth_sessions (
    token_hash bytea PRIMARY KEY CHECK (octet_length(token_hash) = 32),
    user_id uuid NOT NULL REFERENCES user_accounts (id),
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at > created_at),
    revoked_at timestamptz
);

CREATE INDEX auth_sessions_expiry_idx ON auth_sessions (expires_at);
CREATE INDEX auth_sessions_user_idx ON auth_sessions (user_id);

CREATE TABLE security_rate_limits (
    bucket_key text PRIMARY KEY,
    window_expires_at timestamptz NOT NULL,
    hits integer NOT NULL CHECK (hits > 0)
);

CREATE INDEX security_rate_limits_expiry_idx ON security_rate_limits (window_expires_at);
