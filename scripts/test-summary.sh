#!/usr/bin/env bash
# Summarises the last `./mvnw -B verify`: test totals and line coverage, read from the reports Maven
# wrote rather than from anyone's memory. Every test count and coverage figure in the README and in
# docs/upwork-entry.md comes from this script.
#
#   ./mvnw -B verify && ./scripts/test-summary.sh
#
# Totals are summed over target/surefire-reports/TEST-*.xml and target/failsafe-reports/TEST-*.xml
# (the latter only exists when a profile runs failsafe). Coverage is JaCoCo's LINE counter over
# target/site/jacoco/jacoco.csv, which already excludes the generated JAXB bindings.

set -euo pipefail
cd "$(dirname "$0")/.."

sum_reports() {
    local dir="$1"
    if ! compgen -G "$dir/TEST-*.xml" >/dev/null; then
        echo "0 0 0 0 0"
        return
    fi
    # The <testsuite> element carries tests/failures/errors/skipped for its class.
    awk '
        /<testsuite[ >]/ {
            for (i = 1; i <= NF; i++) {
                if ($i ~ /^tests="/)    { v = $i; gsub(/[^0-9]/, "", v); t += v }
                if ($i ~ /^failures="/) { v = $i; gsub(/[^0-9]/, "", v); f += v }
                if ($i ~ /^errors="/)   { v = $i; gsub(/[^0-9]/, "", v); e += v }
                if ($i ~ /^skipped="/)  { v = $i; gsub(/[^0-9]/, "", v); s += v }
            }
            classes++
        }
        END { printf "%d %d %d %d %d\n", t, f, e, s, classes }
    ' "$dir"/TEST-*.xml
}

read -r st sf se ss sc < <(sum_reports target/surefire-reports)
read -r ft ff fe fs fc < <(sum_reports target/failsafe-reports)

printf 'surefire: %d tests in %d classes (%d failures, %d errors, %d skipped)\n' "$st" "$sc" "$sf" "$se" "$ss"
printf 'failsafe: %d tests in %d classes (%d failures, %d errors, %d skipped)\n' "$ft" "$fc" "$ff" "$fe" "$fs"
printf 'total:    %d tests\n' "$((st + ft))"

if [[ -f target/site/jacoco/jacoco.csv ]]; then
    awk -F, 'NR > 1 { missed += $8; covered += $9 }
             END { printf "line coverage: %d of %d lines (%.1f %%)\n", covered, covered + missed, 100 * covered / (covered + missed) }' \
        target/site/jacoco/jacoco.csv
else
    echo "line coverage: no JaCoCo report (run ./mvnw -B verify first)"
fi
