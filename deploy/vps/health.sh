#!/bin/bash
# Looks at what can fail without anybody noticing, and says what is wrong. kryv-health.timer runs it.
. "$(dirname "$0")/common.sh"
wrong=()
older() { [ ! -e "$1" ] || [ -n "$(find "$1" -mmin "+$2")" ]; }

curl -fsS -m 10 -o /dev/null http://127.0.0.1:8080/health/ready 2> /dev/null || wrong+=("the server is not ready")
# Through the proxy, with its name and its certificate. This path does not exist, and only the proxy answers it.
code=$(curl -s -m 10 -o /dev/null -w '%{http_code}' ${KRYV_TEST_CA:+--cacert "$KRYV_TEST_CA"} --resolve "$KRYV_HOST:443:127.0.0.1" "https://$KRYV_HOST/health/live" || true)
[ "$code" = 404 ] || wrong+=("the proxy does not answer with a valid certificate")
# It is renewed about a month before it ends.
echo | timeout 10 openssl s_client -connect 127.0.0.1:443 -servername "$KRYV_HOST" 2> /dev/null \
    | openssl x509 -noout -checkend $((${KRYV_CERTIFICATE_DAYS:-10} * 86400)) > /dev/null 2>&1 || wrong+=("the certificate ends soon, and was not renewed")
[ "$(df --output=pcent / | tr -dc 0-9)" -lt 85 ] || wrong+=("the disk is almost full")
older /var/lib/kryv/last-backup 1560 && wrong+=("there is no backup of the last 26 hours")
systemctl is-failed --quiet kryv-backup.service && wrong+=("the last backup had a problem: journalctl -u kryv-backup says which")
older /var/lib/kryv/last-restore-test 50400 && wrong+=("no backup was restored in the last 35 days")
[ -e /var/run/reboot-required ] && [ -n "$(find /var/run/reboot-required -mmin +2880)" ] && wrong+=("it has needed a restart for two days")

if [ ${#wrong[@]} -gt 0 ]; then
    for it in "${wrong[@]}"; do echo "$name: $it" >&2; done
    exit 1
fi
# The silence is what warns: this also notices that the whole machine is off.
[ -z "$KRYV_HEALTH_URL" ] || curl -fsS -m 10 --retry 3 -o /dev/null "$KRYV_HEALTH_URL" || fail "the address of KRYV_HEALTH_URL does not answer"
echo "$name: everything works"
