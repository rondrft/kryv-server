#!/bin/bash
# Checks the settings, and starts the server or changes it to another version.
. "$(dirname "$0")/common.sh"
[ "$KRYV_ACME_TERMS" = accepted ] || fail "read the terms of whoever gives the certificate, and accept them in /etc/kryv/kryv.env"
case "$KRYV_HOST" in *.example.com | *[!a-z0-9.-]* | '') fail "KRYV_HOST is not the name of this server" ;; esac
docker image inspect "kryv-server:$KRYV_VERSION" > /dev/null 2>&1 || fail "there is no image kryv-server:$KRYV_VERSION"
for secret in KRYV_GITHUB_CLIENT_ID KRYV_GITHUB_CLIENT_SECRET; do
    [ -s "/etc/kryv/secrets/$secret" ] || echo "$name: $secret is empty, so nobody can sign in yet"
done
# A new version can change the tables, and then only the backup goes back. There is nothing to save only if the
# database was never created.
if docker volume inspect kryv_database > /dev/null 2>&1 && [ "${1:-}" != --without-backup ]; then
    running=$(compose ps --services --status running)
    grep -qx database <<< "$running" || compose up --quiet-pull --detach --wait --wait-timeout 180 database
    ./backup.sh save || fail "there is no backup of before; solve it, or use --without-backup"
fi
compose up --quiet-pull --detach --wait --wait-timeout 180 --remove-orphans
systemctl enable --quiet --now kryv-health.timer kryv-backup.timer kryv-restore-test.timer
echo "$name: kryv-server:$KRYV_VERSION is running"
