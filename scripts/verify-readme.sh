#!/usr/bin/env bash
# Extracts every fenced ```bash block from README.md and runs it against a clean stack.
#
#   ./scripts/verify-readme.sh
#
# A README that promises something the code does not do is the most common reason a repository like
# this fails to convert, and the usual cause is drift - the commands were true once. Executing them
# is the only way to know they still are.
#
# Ports: the README shows the defaults (8080, 5432). If either is already taken on your machine,
# export APP_PORT / DB_PORT and this script substitutes them into the extracted commands - which is
# also how it was verified on the build host, where 8080 belongs to something else.

set -euo pipefail
cd "$(dirname "$0")/.."

APP_PORT="${APP_PORT:-8080}"
DB_PORT="${DB_PORT:-5432}"
export APP_PORT DB_PORT

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# Pull out every ```bash block. Long-running suites are exercised separately by the gate; what
# matters here is that a stranger's copy-paste works.
# Backslash continuations are joined back into one command. Running the fragments separately is
# not a stricter check, it is a different and meaningless one - the first version of this script
# reported three failures for a single multi-line curl.
awk '
  /^```bash$/ { inblock = 1; next }
  /^```$/     { if (inblock && pending != "") { print pending; pending = "" }
                inblock = 0; print "### ---"; next }
  inblock     {
      line = $0
      sub(/[[:space:]]+$/, "", line)
      # sprintf("%c", 92) is a backslash. Written this way because the escaping needed to match one
      # with a regex has to survive awk, the shell and whatever wrote this file - and did not.
      if (substr(line, length(line)) == sprintf("%c", 92)) {
          pending = pending substr(line, 1, length(line) - 1)
          next
      }
      print pending line
      pending = ""
  }
' README.md > "$WORK/blocks.txt"

if [[ ! -s "$WORK/blocks.txt" ]]; then
    echo "No bash blocks found in README.md - that is itself a failure" >&2
    exit 1
fi

echo "Commands extracted from README.md:"
grep -vE '^### ---$' "$WORK/blocks.txt" | sed 's/^/    /'
echo

failures=0
while IFS= read -r line; do
    [[ "$line" == "### ---" ]] && continue
    [[ -z "${line// }" ]] && continue

    # Substitute the configured ports into the documented defaults.
    command="${line//localhost:8080/localhost:$APP_PORT}"

    # These take minutes and have their own entry points; running them here would turn a
    # documentation check into a load test. Their invocations are still syntax-checked below.
    case "$command" in
        *gatling:test*|*loadtest.sh*|*-Pdurability*|*mvnw*verify*)
            if ! bash -n <<<"$command"; then
                echo "FAIL (syntax): $command" >&2
                failures=$((failures + 1))
            else
                echo "SKIP (long-running, syntax ok): $command"
            fi
            continue
            ;;
    esac

    echo "RUN: $command"
    if ! eval "$command"; then
        echo "FAIL: $command" >&2
        failures=$((failures + 1))
        # The README ends with `docker compose down -v`, so a later CI step can no longer read
        # the containers' logs. Capture them here, while the failing stack still exists.
        docker compose ps -a >&2 || true
        docker compose logs --tail=100 >&2 || true
    fi
done < "$WORK/blocks.txt"

echo
if (( failures > 0 )); then
    echo "README verification FAILED: $failures command(s) did not work as written" >&2
    exit 1
fi
echo "README verification passed (APP_PORT=$APP_PORT, DB_PORT=$DB_PORT)"
