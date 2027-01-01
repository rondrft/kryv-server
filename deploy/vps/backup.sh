#!/bin/bash
# The encrypted backups, which leave this machine:
#   backup.sh init               creates the place where they go, once
#   backup.sh save               makes one, and deletes the ones of more than 30 days
#   backup.sh test               restores the last one in a database that disappears, and counts what it has
#   backup.sh list               shows the ones that there are
#   backup.sh restore [ID]       puts one in the place of the database of the server
. "$(dirname "$0")/common.sh"
FILE=kryv.dump
KEEP="--keep-within 30d"
mkdir -p /var/lib/kryv

# Reads a backup into an empty database of the given container.
load() {
    backups dump "$1" "/$FILE" | docker exec -i "$2" pg_restore --exit-on-error --single-transaction --no-owner --no-privileges -U kryv -d kryv
}
ask() { docker exec "$1" psql --no-psqlrc -qAt -v ON_ERROR_STOP=1 -U kryv -d kryv -c "$2"; }

case "${1:-}" in
init)
    backups init
    ;;
save)
    database=$(compose ps --quiet database)
    [ -n "$database" ] || fail "the database is not running"
    # restic keeps nothing if the command fails, so one that was cut never looks like a whole one.
    backups backup --host kryv --tag kryv --stdin-filename "$FILE" --stdin-from-command -- \
        docker exec "$database" pg_dump --format=custom --compress=0 --no-owner --no-privileges -U kryv -d kryv
    backups forget --host kryv --tag kryv $KEEP --prune
    touch /var/lib/kryv/last-backup
    echo "$name: saved"
    ;;
test)
    backups check --read-data-subset=10%
    image=$(compose config --format json | python3 -c 'import json, sys; print(json.load(sys.stdin)["services"]["database"]["image"])')
    trap 'docker rm --force --volumes kryv-restore-test > /dev/null 2>&1 || true' EXIT
    docker rm --force --volumes kryv-restore-test > /dev/null 2>&1 || true
    docker run --detach --name kryv-restore-test --network none --tmpfs /var/lib/postgresql --memory 512m \
        -e POSTGRES_USER=kryv -e POSTGRES_DB=kryv -e POSTGRES_HOST_AUTH_METHOD=trust "$image" > /dev/null
    # The image starts once to prepare itself and then again, and only the second one listens to the network.
    for _ in $(seq 60); do docker exec kryv-restore-test pg_isready -q -h 127.0.0.1 -U kryv -d kryv && break; sleep 1; done
    load latest kryv-restore-test
    version=$(ask kryv-restore-test 'SELECT max(version::int) FROM flyway_schema_history WHERE success')
    echo "$name: the last backup opens: $(ask kryv-restore-test 'SELECT count(*) FROM account') accounts, version $version of the tables"
    touch /var/lib/kryv/last-restore-test
    ;;
list)
    backups snapshots
    ;;
restore)
    id=${2:-latest}
    backups snapshots "$id"
    [ -t 0 ] || [ "${KRYV_RESTORE:-}" = yes ] || fail "set KRYV_RESTORE=yes to do this without a terminal"
    if [ "${KRYV_RESTORE:-}" != yes ]; then
        read -r -p "This replaces the database of the server. The one of now stays as kryv_before. Write yes: " answer
        [ "$answer" = yes ] || fail "nothing changed"
    fi
    compose stop proxy server
    database=$(compose ps --quiet database)
    docker exec "$database" psql --no-psqlrc -q -v ON_ERROR_STOP=1 -U kryv -d postgres \
        -c 'DROP DATABASE IF EXISTS kryv_before' -c 'ALTER DATABASE kryv RENAME TO kryv_before' -c 'CREATE DATABASE kryv OWNER kryv'
    if ! load "$id" "$database"; then
        docker exec "$database" psql --no-psqlrc -q -U kryv -d postgres -c 'DROP DATABASE kryv' -c 'ALTER DATABASE kryv_before RENAME TO kryv'
        compose start server proxy
        fail "the backup does not open; the database is the one of before"
    fi
    # Devices that were removed after the backup would come back, so every one has to sign in again.
    ask "$database" "BEGIN; UPDATE session SET revoked_at = now() WHERE revoked_at IS NULL; DELETE FROM login; DELETE FROM passkey_ticket; COMMIT"
    compose up --detach --wait server proxy
    echo "$name: restored. docs/deployment.md says what the users have to do"
    ;;
*)
    fail "use init, save, test, list, or restore [ID]"
    ;;
esac
