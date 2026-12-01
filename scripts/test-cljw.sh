#!/usr/bin/env bash
# Runs the test suites on the cljw runtime, one cljw process per suite
# (`bb test:cljw`, and the cljw job of .github/workflows/bb-test.yml).
#
# Usage: scripts/test-cljw.sh [suite ...]     (no argument: every suite)
#
# One process per suite, because a cljw process that dies (a runtime abort,
# status 128 or more) would otherwise take every later suite with it. A suite
# whose process died is run again, up to 3 attempts, and every death is
# reported: a retry is never silent. A suite that fails its assertions, or
# that cljw cannot load, is not retried.
#
# Environment: CLJW_BIN - cljw binary (default: cljw on PATH)
#
# Exit status: 0 when every suite is green, 1 otherwise.

set -uo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

CLJW="${CLJW_BIN:-cljw}"
MAX_ATTEMPTS=3

run_suite() {
    "$CLJW" -A:cljw:cljw-test -m bb-mcp.cljw-suite "$@"
}

if (( $# > 0 )); then
    suites=("$@")
else
    mapfile -t suites < <(run_suite --list)
fi

if (( ${#suites[@]} == 0 )); then
    echo "test-cljw.sh: no suite to run ($CLJW could not list them)" >&2
    exit 1
fi

failed=()
deaths=()

for suite in "${suites[@]}"; do
    attempt=1
    while :; do
        run_suite "$suite"
        status=$?
        (( status >= 128 )) || break
        deaths+=("$suite (status $status, attempt $attempt)")
        echo "DIED $suite: the cljw process ended with status $status, attempt $attempt of $MAX_ATTEMPTS"
        (( attempt < MAX_ATTEMPTS )) || break
        attempt=$(( attempt + 1 ))
    done
    (( status == 0 )) || failed+=("$suite")
done

echo
echo "cljw: ${#suites[@]} suites, ${#failed[@]} not green, ${#deaths[@]} runtime deaths."
for d in "${deaths[@]}"; do echo "  died: $d"; done
for f in "${failed[@]}"; do echo "  not green: $f"; done

(( ${#failed[@]} == 0 ))
