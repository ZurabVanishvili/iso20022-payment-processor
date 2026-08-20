#!/usr/bin/env bash
# Runs the ingest load test against the compose stack and prints the summary.
#
#   docker compose up -d --build
#   ./scripts/loadtest.sh                    # defaults: 500 req/s for 300s
#   LOAD_RATE=300 LOAD_DURATION=60 ./scripts/loadtest.sh
#
# The driver pre-signs every payload before the first request. Signing on the request path put the
# bottleneck in the generator rather than the service - the first run of this test reported 42 req/s
# with zero 429s, which is the signature of a saturated load generator, not a saturated server.

set -euo pipefail
cd "$(dirname "$0")/.."

PORT="${APP_PORT:-8080}"
RATE="${LOAD_RATE:-500}"
DURATION="${LOAD_DURATION:-300}"
RAMP="${LOAD_RAMP:-30}"

echo "Target: ${RATE} req/s for ${DURATION}s (ramp ${RAMP}s) against http://localhost:${PORT}"
curl -fsS "http://localhost:${PORT}/actuator/health" >/dev/null \
  || { echo "The stack is not healthy. Run: docker compose up -d --build && ./scripts/cold-start.sh" >&2; exit 1; }

./mvnw -B gatling:test -Ploadtest \
  -Dloadtest.baseUrl="http://localhost:${PORT}" \
  -Dloadtest.rate="${RATE}" \
  -Dloadtest.duration="${DURATION}" \
  -Dloadtest.ramp="${RAMP}"
