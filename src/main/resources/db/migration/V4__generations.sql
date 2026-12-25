-- Changing the vault key encrypts everything again. The new contents are a generation of their own, which
-- nobody sees until all of it is here. Then it takes the place of the previous one, at once.
ALTER TABLE account ADD COLUMN generation BIGINT NOT NULL DEFAULT 1;

ALTER TABLE record ADD COLUMN generation BIGINT NOT NULL DEFAULT 1;
ALTER TABLE record DROP CONSTRAINT record_pkey;
ALTER TABLE record ADD PRIMARY KEY (account_id, generation, id);
DROP INDEX record_seq;
DROP INDEX record_project;
CREATE INDEX record_seq ON record (account_id, generation, seq);
CREATE INDEX record_project ON record (account_id, generation, project_id);

ALTER TABLE link ADD COLUMN generation BIGINT NOT NULL DEFAULT 1;
ALTER TABLE link DROP CONSTRAINT link_pkey;
ALTER TABLE link ADD PRIMARY KEY (account_id, generation, seq);

-- Whoever writes has to say which one.
ALTER TABLE record ALTER COLUMN generation DROP DEFAULT;
ALTER TABLE link ALTER COLUMN generation DROP DEFAULT;

-- The generation that a device is sending, which is the one after the one of the account.
CREATE TABLE rotation (
    account_id UUID PRIMARY KEY REFERENCES account (id) ON DELETE CASCADE,
    id BYTEA NOT NULL CHECK (octet_length(id) = 16),
    device_id UUID NOT NULL REFERENCES device (id) ON DELETE CASCADE,
    seq BIGINT NOT NULL DEFAULT 0,
    head BYTEA NOT NULL CHECK (octet_length(head) = 32),
    link_bytes BIGINT NOT NULL DEFAULT 0,
    started_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX rotation_started ON rotation (started_at);
