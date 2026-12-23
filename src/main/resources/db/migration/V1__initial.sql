CREATE TABLE account (
    id UUID PRIMARY KEY,
    plan TEXT NOT NULL CHECK (plan IN ('free', 'pro')),
    created_at TIMESTAMPTZ NOT NULL,
    -- The last link of the chain of changes. The server cannot compute the code in it.
    seq BIGINT NOT NULL DEFAULT 0,
    head BYTEA NOT NULL CHECK (octet_length(head) = 32)
);

-- The subject is the numeric id of the provider. A user name can change hands, so it is only shown.
CREATE TABLE identity (
    provider TEXT NOT NULL,
    subject BIGINT NOT NULL,
    account_id UUID NOT NULL REFERENCES account (id) ON DELETE CASCADE,
    login TEXT NOT NULL,
    PRIMARY KEY (provider, subject)
);
CREATE UNIQUE INDEX identity_account ON identity (account_id, provider);

CREATE TABLE device (
    id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES account (id) ON DELETE CASCADE,
    public_key BYTEA NOT NULL UNIQUE CHECK (octet_length(public_key) = 32),
    name TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    last_seen_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ
);
CREATE INDEX device_account ON device (account_id);

-- Tokens are random, so a plain SHA-256 is enough: there is nothing to guess.
CREATE TABLE session (
    id UUID PRIMARY KEY,
    family UUID NOT NULL,
    device_id UUID NOT NULL REFERENCES device (id) ON DELETE CASCADE,
    access_hash BYTEA NOT NULL UNIQUE,
    access_expires_at TIMESTAMPTZ NOT NULL,
    refresh_hash BYTEA NOT NULL UNIQUE,
    refresh_expires_at TIMESTAMPTZ NOT NULL,
    signed_in_at TIMESTAMPTZ NOT NULL,
    used_at TIMESTAMPTZ,
    replaced_by UUID,
    revoked_at TIMESTAMPTZ
);
CREATE INDEX session_device ON session (device_id);
CREATE INDEX session_family ON session (family);

CREATE TABLE request_nonce (
    device_id UUID NOT NULL REFERENCES device (id) ON DELETE CASCADE,
    nonce BYTEA NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (device_id, nonce)
);
CREATE INDEX request_nonce_expiry ON request_nonce (expires_at);

-- One sign-in in a browser, from opening it to the exchange of its code.
CREATE TABLE login (
    id UUID PRIMARY KEY,
    stage TEXT NOT NULL CHECK (stage IN ('started', 'returned', 'identified', 'approved')),
    cookie_hash BYTEA NOT NULL UNIQUE,
    provider TEXT NOT NULL,
    state_hash BYTEA UNIQUE,
    nonce TEXT NOT NULL,
    provider_verifier TEXT,
    challenge BYTEA NOT NULL,
    port INTEGER NOT NULL,
    client_state TEXT NOT NULL,
    device_name TEXT NOT NULL,
    account_id UUID REFERENCES account (id) ON DELETE CASCADE,
    subject BIGINT,
    login_name TEXT,
    code_hash BYTEA UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX login_expiry ON login (expires_at);

-- The vault key, wrapped on the device. The server neither reads nor understands it.
CREATE TABLE wrapped_keys (
    account_id UUID PRIMARY KEY REFERENCES account (id) ON DELETE CASCADE,
    version BIGINT NOT NULL,
    contents BYTEA NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE record (
    account_id UUID NOT NULL REFERENCES account (id) ON DELETE CASCADE,
    id BYTEA NOT NULL CHECK (octet_length(id) = 16),
    project_id BYTEA NOT NULL CHECK (octet_length(project_id) = 16),
    rev BIGINT NOT NULL CHECK (rev > 0),
    is_deleted BOOLEAN NOT NULL,
    is_history BOOLEAN NOT NULL,
    -- Absent once the user stops synchronizing the project.
    payload BYTEA,
    seq BIGINT NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (account_id, id)
);
CREATE INDEX record_seq ON record (account_id, seq);
CREATE INDEX record_project ON record (account_id, project_id);
CREATE INDEX record_history ON record (updated_at) WHERE is_history;

CREATE TABLE link (
    account_id UUID NOT NULL REFERENCES account (id) ON DELETE CASCADE,
    seq BIGINT NOT NULL,
    contents BYTEA NOT NULL,
    code BYTEA NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (account_id, seq)
);

CREATE TABLE passkey (
    id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES account (id) ON DELETE CASCADE,
    credential_id BYTEA NOT NULL UNIQUE,
    credential BYTEA NOT NULL,
    sign_count BIGINT NOT NULL,
    is_backup_eligible BOOLEAN NOT NULL,
    is_backed_up BOOLEAN NOT NULL,
    name TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    last_used_at TIMESTAMPTZ
);
CREATE INDEX passkey_account ON passkey (account_id);

-- Lets the browser of a signed-in user add a passkey, once.
CREATE TABLE passkey_ticket (
    ticket_hash BYTEA PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES account (id) ON DELETE CASCADE,
    device_id UUID NOT NULL REFERENCES device (id) ON DELETE CASCADE,
    challenge BYTEA NOT NULL,
    name TEXT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE recovery_code (
    code_hash BYTEA PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES account (id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX recovery_code_account ON recovery_code (account_id);

-- What happened, without names, addresses or tokens.
CREATE TABLE security_event (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    at TIMESTAMPTZ NOT NULL,
    kind TEXT NOT NULL,
    account_id UUID REFERENCES account (id) ON DELETE CASCADE,
    device_id UUID
);
CREATE INDEX security_event_account ON security_event (account_id, id);
CREATE INDEX security_event_at ON security_event (at);
