#!/usr/bin/env bash
# Measures cold start honestly: from `docker compose up` to the application reporting UP.
#
# The non-functional target is "cold start to healthy in under 30 seconds via
# docker compose up". The number that matters is therefore the whole wall clock - including
# the time compose spends waiting on dependency healthchecks - not just the application's
# own boot. Timing only the app would be measuring the easy part.
#
#   ./scripts/cold-start.sh
#
# Image build time is NOT counted, and that exclusion is deliberate rather than convenient:
# a first build downloads the entire dependency tree, which is a network measurement, not a
# start-up one. Run `docker compose build` first.

set -euo pipefail

cd "$(dirname "$0")/.."

PORT="${APP_PORT:-8080}"
URL="http://localhost:${PORT}/actuator/health"
BUDGET_SECONDS="${HEALTH_BUDGET_SECONDS:-30}"
DEADLINE_SECONDS="${HEALTH_DEADLINE_SECONDS:-180}"

echo "Stopping any running stack so this is a genuine cold start..."
docker compose down --remove-orphans >/dev/null 2>&1 || true

# Pull before the clock starts. A missing image turns this into a bandwidth measurement:
# the first run of an earlier version of this script reported 43s, 36s of which was Docker
# fetching kafka-native. Pre-pulling makes the number reproducible and about start-up.
echo "Ensuring images are present (not counted)..."
docker compose pull --quiet >/dev/null 2>&1 || true

# Every container that declares a healthcheck must actually reach healthy. A probe that can
# never pass is worse than no probe: it reports a working component as broken forever, and then
# nobody believes any of them. The kafka probe used a bash builtin under busybox and had failed
# 3,836 consecutive times while the broker served traffic perfectly - invisible because the app
# depends on kafka with service_started, so nothing ever read it (T021).
assert_healthchecks_pass() {
    local deadline=$(( $(date +%s) + ${HEALTHCHECK_DEADLINE_SECONDS:-60} ))

    while :; do
        local failed=0 report=""
        for service in $(docker compose config --services); do
            local cid status streak
            cid=$(docker compose ps -q "$service" 2>/dev/null) || true
            [[ -n "$cid" ]] || continue

            status=$(docker inspect \
                --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' \
                "$cid" 2>/dev/null || echo none)
            [[ "$status" == "none" ]] && continue

            streak=$(docker inspect --format '{{.State.Health.FailingStreak}}' "$cid" 2>/dev/null || echo '?')
            report+="  ${service}: ${status} (failing streak ${streak})"$'\n'
            [[ "$status" == "healthy" ]] || failed=1
        done

        if (( failed == 0 )); then
            printf 'HEALTHCHECKS: every declared probe reports healthy\n%s' "$report"
            return 0
        fi

        if (( $(date +%s) >= deadline )); then
            printf 'FAIL: a declared healthcheck never reached healthy\n%s' "$report" >&2
            return 1
        fi
        sleep 2
    done
}

start=$(date +%s)
docker compose up -d >/dev/null
echo "compose up returned after $(( $(date +%s) - start ))s; polling ${URL}"

while true; do
    elapsed=$(( $(date +%s) - start ))

    if body=$(curl -fsS --max-time 2 "$URL" 2>/dev/null) && [[ "$body" == *'"status":"UP"'* ]]; then
        echo "COLD START: healthy after ${elapsed}s (budget ${BUDGET_SECONDS}s)"
        if (( elapsed > BUDGET_SECONDS )); then
            echo "FAIL: exceeded the ${BUDGET_SECONDS}s cold-start budget" >&2
            exit 1
        fi
        # Deliberately after the budget check, so waiting on a slow dependency probe can never
        # inflate the cold-start number this script exists to report.
        assert_healthchecks_pass || exit 1
        exit 0
    fi

    if (( elapsed >= DEADLINE_SECONDS )); then
        echo "FAIL: not healthy after ${elapsed}s" >&2
        docker compose ps >&2 || true
        docker compose logs --tail=40 app >&2 || true
        exit 1
    fi

    sleep 1
done
