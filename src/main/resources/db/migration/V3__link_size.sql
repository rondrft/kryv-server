-- A link takes more than its contents: its code and its row.
UPDATE account a SET link_bytes = link_bytes + 128 * (SELECT count(*) FROM link WHERE account_id = a.id);

-- The ones that were halfway before the previous version do not say when the user proved who they are.
DELETE FROM login;
