#!/bin/bash
# Prepares a clean Debian 13 to run the server, as root:
#   setup.sh
# It can run again: it only changes what is missing. docs/vps.md says what it does and why.
set -euo pipefail
fail() { echo "setup: $1" >&2; exit 1; }
say() { echo "setup: $1"; }

[ "$(id -u)" = 0 ] || fail "run it as root"
. /etc/os-release
[ "$ID $VERSION_ID" = "debian 13" ] || fail "this was only tried in Debian 13"
here=$(cd "$(dirname "$0")" && pwd)
[ "$here" = /opt/kryv ] || fail "put this folder in /opt/kryv"

# Without a key, turning the passwords off would leave everybody outside.
keys=no
for home in /root /home/*; do [ -s "$home/.ssh/authorized_keys" ] && keys=yes; done
[ "$keys" = yes ] || fail "no user has an SSH key: add one first, and check that it opens the machine"

say "packages"
export DEBIAN_FRONTEND=noninteractive
apt-get update -q >/dev/null
apt-get install -y -q --no-install-recommends ca-certificates curl docker-cli docker-compose docker.io fail2ban \
    openssh-client python3-systemd restic ufw unattended-upgrades >/dev/null

say "only keys in SSH"
install -m 644 /dev/stdin /etc/ssh/sshd_config.d/00-kryv.conf <<'CONF'
PasswordAuthentication no
KbdInteractiveAuthentication no
PermitRootLogin prohibit-password
X11Forwarding no
AllowAgentForwarding no
MaxAuthTries 3
CONF
sshd -t
# The first value wins, so another file could have changed them before.
[ "$(sshd -T | grep -c -E '^(passwordauthentication|kbdinteractiveauthentication) no$')" = 2 ] || fail "SSH still accepts passwords"
systemctl reload ssh

say "firewall"
ufw default deny incoming >/dev/null
ufw default allow outgoing >/dev/null
for port in ${KRYV_SSH_PORT:-22}/tcp 80/tcp 443/tcp; do ufw allow "$port" >/dev/null; done
ufw --force enable >/dev/null

say "addresses that try SSH again and again"
install -m 644 /dev/stdin /etc/fail2ban/jail.d/kryv.conf <<CONF
[sshd]
enabled = true
backend = systemd
port = ${KRYV_SSH_PORT:-22}
maxretry = 5
findtime = 10m
bantime = 1h
bantime.increment = true
CONF
systemctl enable --quiet fail2ban
systemctl restart fail2ban

say "security updates, with a restart at 4:30 when they need one"
install -m 644 /dev/stdin /etc/apt/apt.conf.d/52kryv <<'CONF'
APT::Periodic::Update-Package-Lists "1";
APT::Periodic::Unattended-Upgrade "1";
Unattended-Upgrade::Automatic-Reboot "true";
Unattended-Upgrade::Automatic-Reboot-Time "04:30";
Unattended-Upgrade::Remove-Unused-Dependencies "true";
CONF

say "logs that do not fill the disk"
mkdir -p /etc/systemd/journald.conf.d /etc/docker
install -m 644 /dev/stdin /etc/systemd/journald.conf.d/kryv.conf <<'CONF'
[Journal]
SystemMaxUse=300M
MaxRetentionSec=30day
CONF
systemctl restart systemd-journald
docker='{"log-driver": "journald", "live-restore": true, "userland-proxy": false}'
if [ "$(cat /etc/docker/daemon.json 2>/dev/null)" != "$docker" ]; then
    [ ! -e /etc/docker/daemon.json ] || fail "/etc/docker/daemon.json is not the one of Kryv: this machine has another service"
    echo "$docker" > /etc/docker/daemon.json
    systemctl restart docker
fi

say "settings and secrets"
install -d -m 700 /etc/kryv /etc/kryv/secrets
[ -e /etc/kryv/kryv.env ] || install -m 600 "$here/kryv.env.example" /etc/kryv/kryv.env
# The containers read each file with their own user. Nobody else can enter the folder.
new() { [ -s "/etc/kryv/secrets/$1" ] || { head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n' > "/etc/kryv/secrets/$1"; }; chmod 444 "/etc/kryv/secrets/$1"; }
new KRYV_DB_PASSWORD
new RESTIC_PASSWORD
for name in KRYV_GITHUB_CLIENT_ID KRYV_GITHUB_CLIENT_SECRET; do
    [ -e "/etc/kryv/secrets/$name" ] || install -m 444 /dev/null "/etc/kryv/secrets/$name"
done
[ -e /etc/kryv/backup_key ] || ssh-keygen -q -t ed25519 -N '' -C kryv-backup -f /etc/kryv/backup_key

say "timers"
install -m 644 "$here"/units/* /etc/systemd/system/
systemctl daemon-reload
say "done. Now fill in /etc/kryv/kryv.env, and go on with docs/vps.md"
