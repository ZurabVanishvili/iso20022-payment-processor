#!/usr/bin/env bash
# Measures what the JPA starter costs per Spring context (ADR 0009), from the last test run's logs.
#
#   ./mvnw -B clean verify && ./scripts/measure-jpa-bootstrap.sh
#
# For every context the suite builds, Hibernate logs "Processing PersistenceUnitInfo" when it starts
# building the EntityManagerFactory and Spring logs "Initialized JPA EntityManagerFactory" when it is
# done. Both lines are structured JSON with an @timestamp, captured in the surefire XML reports. This
# pairs them per report file and prints the median, the maximum and the total.

set -euo pipefail
cd "$(dirname "$0")/.."

compgen -G "target/surefire-reports/TEST-*.xml" >/dev/null \
    || { echo "No surefire reports; run ./mvnw -B clean verify first" >&2; exit 1; }

for report in $(grep -l "Processing PersistenceUnitInfo" target/surefire-reports/TEST-*.xml); do
    grep -oE '"@timestamp":"[^"]+".*"message":"[^"]*(Processing PersistenceUnitInfo|Initialized JPA EntityManagerFactory)' "$report" \
        | sed -E 's/^"@timestamp":"[0-9-]+T([0-9:.]+)Z".*"message":"[^"]*(Processing|Initialized).*/\1 \2/' \
        | awk '{
              split($1, t, ":"); secs = t[1] * 3600 + t[2] * 60 + t[3]
              if ($2 == "Processing") { start = secs }
              else if (start != "") { printf "%.3f\n", secs - start; start = "" }
          }'
done | sort -n | awk '
    { v[NR] = $1; total += $1 }
    END {
        if (NR == 0) { print "no EntityManagerFactory builds found in the reports"; exit 1 }
        median = (NR % 2) ? v[(NR + 1) / 2] : (v[NR / 2] + v[NR / 2 + 1]) / 2
        printf "EntityManagerFactory builds: %d\nmedian: %.3f s\nmax:    %.3f s\ntotal:  %.3f s\n", NR, median, v[NR], total
    }'
