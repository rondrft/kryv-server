#!/bin/sh
# Makes a backup of the database that only its owner can read:
#   DATABASE=postgresql://kryv@db.example.com/kryv tools/backup.sh FILE
# It needs the client tools of PostgreSQL, of the version of the server or later. The password goes in the file
# that PGPASSFILE names. The backup is not encrypted: docs/deployment.md says what it has.
set -eu
umask 077
fail() { echo "backup: $1" >&2; exit 1; }

[ $# -eq 1 ] || fail "say the file of the backup"
[ -n "${DATABASE:-}" ] || fail "DATABASE is missing"
# The other users of the computer can see the arguments of a program.
case "$DATABASE" in *://*:*@* | *password=*) fail "DATABASE has a password: put it in the file of PGPASSFILE" ;; esac
[ ! -e "$1" ] || fail "$1 already exists"

# So that one that was cut never looks like a whole one.
trap 'rm -f "$1.part"' EXIT
pg_dump --no-password --format=custom --no-owner --no-privileges --file="$1.part" "$DATABASE"
pg_restore --list "$1.part" | grep -q 'TABLE DATA public flyway_schema_history' || fail "the database is not the one of Kryv"
mv "$1.part" "$1"
echo "backup: $1, $(wc -c < "$1") bytes"
