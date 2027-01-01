# Read by the other scripts.
set -euo pipefail
name=$(basename "$0" .sh)
fail() { echo "$name: $1" >&2; exit 1; }
[ "$(id -u)" = 0 ] || fail "run it as root"
set -a
. /etc/kryv/kryv.env
set +a
cd /opt/kryv
compose() { docker compose --env-file /etc/kryv/kryv.env "$@"; }
backups() {
    RESTIC_PASSWORD_FILE=/etc/kryv/secrets/RESTIC_PASSWORD RESTIC_CACHE_DIR=/var/cache/kryv-restic \
        restic --quiet --retry-lock 10m -o sftp.args='-i /etc/kryv/backup_key -o BatchMode=yes -o UserKnownHostsFile=/etc/kryv/backup_host' "$@"
}
