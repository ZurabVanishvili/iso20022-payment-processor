#!/usr/bin/env bash
# Posts the sample messages in demo/messages/ to a running stack and prints what came back.
#
#   docker compose up -d --build --wait
#   ./demo/send.sh                       # or: BASE_URL=http://localhost:18080 ./demo/send.sh
#
# Every message is synthetic: test-convention BICs (location code 00), IBANs with check digits 00
# (which no real IBAN can have) and invented party names. The signed messages are signed with the
# TEST-ONLY key in src/test/resources/pki, which the demo stack is configured to trust.
#
# Needs bash and curl only. Re-running against the same stack is safe: the valid message then comes
# back as a replay (202, same Location), which is the idempotency guarantee working.

set -euo pipefail
cd "$(dirname "$0")"

BASE_URL="${BASE_URL:-http://localhost:${APP_PORT:-8080}}"
ENDPOINT="$BASE_URL/v1/payments/instructions"
MSG_ID="DEMO-SEND-0001"

if ! curl -fsS "$BASE_URL/actuator/health" >/dev/null 2>&1; then
    echo "The application is not reachable at $BASE_URL." >&2
    echo "Start it with: docker compose up -d --build --wait" >&2
    exit 1
fi

# Pulls one string field out of a flat JSON body without needing jq.
field() {
    sed -n "s/.*\"$1\":\"\([^\"]*\)\".*/\1/p" <<<"$2" | head -n 1
}

# POSTs one file and prints status, Location and a one-line summary of any problem document.
send() {
    local label="$1" file="$2" expected="$3"
    local headers body status location
    headers="$(mktemp)"
    body="$(curl -sS -o - -D "$headers" -X POST "$ENDPOINT" \
        -H 'Content-Type: application/xml' --data-binary "@messages/$file")"
    status="$(awk 'toupper($1) ~ /^HTTP/ {code=$2} END {print code}' "$headers")"
    location="$(awk 'tolower($1) == "location:" {print $2}' "$headers" | tr -d '\r')"
    rm -f "$headers"

    local verdict="as expected"
    [[ "$status" == "$expected" ]] || verdict="UNEXPECTED (wanted $expected)"

    printf '\n%s\n' "== $label  [messages/$file]"
    printf '   HTTP %s  %s\n' "$status" "$verdict"
    [[ -n "$location" ]] && printf '   Location: %s\n' "$location"
    if [[ -n "$body" ]]; then
        printf '   type:   %s\n' "$(field type "$body")"
        printf '   title:  %s\n' "$(field title "$body")"
        printf '   detail: %s\n' "$(field detail "$body")"
        local errors
        errors="$(grep -o '"xpath":"[^"]*"' <<<"$body" | sed 's/"xpath":"\(.*\)"/\1/' || true)"
        [[ -n "$errors" ]] && sed 's/^/   violation at: /' <<<"$errors"
    fi
    [[ "$status" == "$expected" ]]
}

failures=0
send "1. Valid signed pain.001"                          01-valid.xml               202 || failures=$((failures + 1))
send "2. Duplicate: the same bytes again (client retry)" 02-duplicate.xml           202 || failures=$((failures + 1))
send "3. Same MsgId, different payload"                  03-conflict-same-msgid.xml 409 || failures=$((failures + 1))
send "4. Schema-invalid document"                        04-invalid-xsd.xml         400 || failures=$((failures + 1))
send "5. Signed, then altered in transit"                05-tampered-signature.xml  401 || failures=$((failures + 1))

# The 202 means committed, not published. Give the relay and the sweeper a moment.
printf '\n%s\n' "== 6. Status of $MSG_ID (after the relay has published it)"
status_body=""
for _ in $(seq 1 20); do
    status_body="$(curl -fsS "$ENDPOINT/$MSG_ID")"
    [[ "$(field status "$status_body")" == "PUBLISHED" ]] && break
    sleep 0.5
done
printf '   status: %s\n' "$(field status "$status_body")"
printf '   transitions: %s\n' "$(grep -o '"toStatus":"[^"]*"' <<<"$status_body" | sed 's/"toStatus":"\(.*\)"/\1/' | paste -sd' ' -)"
[[ "$(field status "$status_body")" == "PUBLISHED" ]] || failures=$((failures + 1))

printf '\n'
if (( failures == 0 )); then
    echo "All demo requests behaved as documented."
else
    echo "$failures demo step(s) did not behave as documented." >&2
    exit 1
fi
