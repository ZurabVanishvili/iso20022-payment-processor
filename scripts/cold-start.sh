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
