#!/bin/sh
# Restores a backup of tools/backup.sh into an empty database, which has to exist:
#   DATABASE=postgresql://kryv@db.example.com/kryv_new tools/restore.sh [--end-sessions] FILE
# --end-sessions is for a backup that is not the last state: devices that were removed after it would come back,
# so every one has to sign in again.
set -eu
fail() { echo "restore: $1" >&2; exit 1; }

end=no
if [ "${1:-}" = --end-sessions ]; then end=yes; shift; fi
[ $# -eq 1 ] || fail "say the file of the backup"
[ -r "$1" ] || fail "cannot read $1"
[ -n "${DATABASE:-}" ] || fail "DATABASE is missing"
case "$DATABASE" in *://*:*@* | *password=*) fail "DATABASE has a password: put it in the file of PGPASSFILE" ;; esac

ask() { psql --no-password --no-psqlrc --quiet --tuples-only --no-align --set=ON_ERROR_STOP=1 --command="$1" "$DATABASE"; }
tables=$(ask "SELECT count(*) FROM pg_tables WHERE schemaname NOT IN ('pg_catalog', 'information_schema')")
[ "$tables" = 0 ] || fail "the database is not empty"

pg_restore --no-password --exit-on-error --single-transaction --no-owner --no-privileges --dbname="$DATABASE" "$1"
if [ "$end" = yes ]; then
    ask "BEGIN; UPDATE session SET revoked_at = now() WHERE revoked_at IS NULL; DELETE FROM login; DELETE FROM passkey_ticket; COMMIT"
fi
echo "restore: $(ask 'SELECT count(*) FROM account') accounts, version $(ask 'SELECT max(version::int) FROM flyway_schema_history WHERE success') of the tables"
echo "restore: start one server on it with KRYV_MIGRATE=check before opening it to anybody"
