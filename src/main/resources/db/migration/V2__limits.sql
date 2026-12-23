-- Links are never deleted, because new devices need all of them, so they count as storage too.
ALTER TABLE account ADD COLUMN link_bytes BIGINT NOT NULL DEFAULT 0;
UPDATE account a SET link_bytes =
    (SELECT coalesce(sum(octet_length(contents)), 0) FROM link WHERE account_id = a.id);

-- When the user proved who they are, which can be some time before the code is exchanged.
ALTER TABLE login ADD COLUMN identified_at TIMESTAMPTZ;
-- The end of the time to choose a device to replace, which asking again does not move.
ALTER TABLE login ADD COLUMN choice_until TIMESTAMPTZ;
