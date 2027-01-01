#!/bin/bash
# The encrypted backups, which leave this machine:
#   backup.sh init               creates the place where they go, once
#   backup.sh save               makes one, and deletes the ones of more than 30 days
#   backup.sh test               restores the last one in a database that disappears, and counts what it has
#   backup.sh list               shows the ones that there are
#   backup.sh restore [ID]       puts one in the place of the database of the server
. "$(dirname "$0")/common.sh"
FILE=kryv.dump
# The last two are for a clock that jumps ahead: the first one alone would then delete every backup of before.
KEEP="--keep-within 30d --keep-last 72 --keep-daily 30"
mkdir -p /var/lib/kryv
# One at a time: a backup in the middle of a restore would save an empty database.
exec 9> /var/lib/kryv/backup.lock
flock --wait 1800 9 || fail "another backup or restore has not ended in half an hour"

# Reads a backup into an empty database of the given container.
load() {
    backups dump "$1" "/$FILE" | docker exec -i "$2" pg_restore --exit-on-error --single-transaction --no-owner --no-privileges -U kryv -d kryv
}
ask() { docker exec "$1" psql --no-psqlrc -qAt -v ON_ERROR_STOP=1 -U kryv -d "${3:-kryv}" -c "$2"; }

# Deleting old backups with a wrong clock could delete the good ones.
check_clock() {
    [ "$(timedatectl show -p NTPSynchronized --value)" = yes ] || fail "saved, but the clock is not synchronized, so no old backup was deleted"
    backups snapshots --host kryv --tag kryv --json | python3 -c '
import datetime, json, re, sys
limit = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(hours=1)
times = [re.sub(r"\.\d+", "", it["time"]).replace("Z", "+00:00") for it in json.load(sys.stdin)]
sys.exit(any(datetime.datetime.fromisoformat(it) > limit for it in times))' \
        || fail "saved, but there is a backup from the future, so no old one was deleted: look at the list, and forget that one with restic"
}

# What an interrupted restore leaves behind. The database of before is never deleted here.
restart_as_before() {
    set +e
    trap '' HUP INT TERM
    if [ -n "$before" ] && [ "$(ask "$database" "SELECT 1 FROM pg_database WHERE datname = '$before'" postgres)" = 1 ]; then
        docker exec "$database" psql --no-psqlrc -q -v ON_ERROR_STOP=1 -U kryv -d postgres \
            -c 'DROP DATABASE IF EXISTS kryv WITH (FORCE)' -c "ALTER DATABASE $before RENAME TO kryv" \
            || { echo "$name: the database of before is $before, and could not go back to its place. The server stays stopped" >&2; return; }
    fi
    compose start server proxy
    echo "$name: nothing was restored; the database is the one of before" >&2
}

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
    touch /var/lib/kryv/last-backup
    check_clock
    # Only the locks of a process that no longer exists.
    backups unlock
    # shellcheck disable=SC2086
    backups forget --host kryv --tag kryv $KEEP --prune
    echo "$name: saved"
    ;;
test)
    backups check --read-data-subset=10%
    image=$(compose config --format json | python3 -c 'import json, sys; print(json.load(sys.stdin)["services"]["database"]["image"])')
    trap 'docker rm --force --volumes kryv-restore-test > /dev/null 2>&1 || true' EXIT
    docker rm --force --volumes kryv-restore-test > /dev/null 2>&1 || true
    docker run --detach --name kryv-restore-test --network none --memory 512m \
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
        read -r -p "This replaces the database of the server, and the one of now stays with another name. Write yes: " answer
        [ "$answer" = yes ] || fail "nothing changed"
    fi
    database=$(compose ps --quiet database)
    [ -n "$database" ] || fail "the database is not running"
    before=
    trap restart_as_before EXIT
    trap 'exit 1' HUP INT TERM
    compose stop proxy server
    # With the time, so that a second restore never touches the database that the first one put aside.
    before=kryv_before_$(date -u +%Y%m%d%H%M%S)
    docker exec "$database" psql --no-psqlrc -q -v ON_ERROR_STOP=1 -U kryv -d postgres \
        -c "ALTER DATABASE kryv RENAME TO $before" -c 'CREATE DATABASE kryv OWNER kryv'
    load "$id" "$database"
    # Devices that were removed after the backup would come back, so every one has to sign in again.
    ask "$database" "BEGIN; UPDATE session SET revoked_at = now() WHERE revoked_at IS NULL; DELETE FROM login; DELETE FROM passkey_ticket; COMMIT"
    trap - EXIT
    compose up --detach --wait server proxy
    echo "$name: restored. The database of before is $before. docs/deployment.md says what the users have to do"
    ;;
*)
    fail "use init, save, test, list, or restore [ID]"
    ;;
esac
