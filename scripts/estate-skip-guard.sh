#!/usr/bin/env bash
# The green-that-isn't guard.
#
# Twice in one session an estate run reported "Tests run: 1839, Failures: 0, Errors: 0" while
# SILENTLY SKIPPING 205 extra classes: a wedged Docker VM meant every @Testcontainers class
# skipped and only four erred outright. Read the first two numbers and that is a passing build.
# The signature was documented in docs/process/estate-gate.md §9 - which means catching it
# depended on a human remembering to look at a number that was not the number they were
# looking for.
#
# So it asserts. Skips above the known baseline fail the build, and the message says what the
# usual cause is. A control that only works when someone remembers it is not a control.
#
# Baseline: the estate's 5 deliberate skips. Override for a tier that legitimately skips more:
#   ./mvnw test -Destate.max-skipped=N
#
# THE DENOMINATOR MUST BE THIS RUN. Surefire never deletes stale reports, so a renamed or
# removed class leaves its old XML behind and this script would sum both - which is precisely
# how it refused a green build after the package rename. The pom clears the reports directory
# at process-test-classes so the count here is true rather than approximately true. A guard
# reading the wrong denominator is the failure it was written to catch, wearing its uniform.
set -uo pipefail

REPORTS="${1:-target/surefire-reports}"
MAX="${2:-5}"
TEST_FILTER="${3:-}"
EXPECTED_TOTAL="${4:-}"

# A targeted run (-Dtest=Foo) leaves the PREVIOUS run's reports in place, so the directory is
# not this run's result and the count would be meaningless. Guard the estate, not the inner
# loop. (Maven renders an unset property as the literal placeholder.)
if [ -n "$TEST_FILTER" ] && [ "$TEST_FILTER" != '${test}' ]; then
  echo "[skip-guard] targeted run (-Dtest=$TEST_FILTER) - the estate guard does not apply"
  exit 0
fi

if [ ! -d "$REPORTS" ]; then
  echo "[skip-guard] no surefire reports at $REPORTS - nothing to check"
  exit 0
fi

# Sum the skipped= attribute across every suite report. One awk pass, no XML parser needed:
# the attribute is emitted once per <testsuite> element on the opening line.
SKIPPED=$(grep -ho 'skipped="[0-9]*"' "$REPORTS"/*.xml 2>/dev/null \
  | grep -o '[0-9]*' | awk '{ s += $1 } END { print s + 0 }')

# THE TOTAL, not only the skips. "1844 with 5 skipped" passes a skip check and so does "1200
# with 5 skipped" - a whole tier failing to run looks identical from the skip count alone. This
# assertion was impossible while stale reports contaminated the directory; it is possible now
# that the pom clears it, which is the second thing that fix bought.
if [ -n "${EXPECTED_TOTAL:-}" ] && [ "$EXPECTED_TOTAL" != '${estate.expected-tests}' ] && [ "$EXPECTED_TOTAL" != "0" ]; then
  TOTAL=$(grep -ho 'tests="[0-9]*"' "$REPORTS"/*.xml 2>/dev/null | grep -o '[0-9]*' | awk '{ s += $1 } END { print s + 0 }')
  if [ "$TOTAL" != "$EXPECTED_TOTAL" ]; then
    cat >&2 <<TOTALMSG
[skip-guard] REFUSING: $TOTAL tests ran, expected $EXPECTED_TOTAL.

  FEWER than expected means something did not run - a tier excluded, a profile misapplied, a
  class that failed to load. That is invisible in the failure count, which is why it is checked.
  MORE means tests were added: good, and the number is updated deliberately, in the commit that
  adds them, so the count keeps meaning something.

      ./mvnw test -Destate.expected-tests=$TOTAL     (or 0 to disable for one run)
TOTALMSG
    exit 1
  fi
fi

if [ "$SKIPPED" -gt "$MAX" ]; then
  cat >&2 <<MSG
[skip-guard] REFUSING a green build: $SKIPPED tests skipped, baseline is $MAX.

  A run with zero failures and an inflated skip count is NOT a green estate - it is most
  often a NO-DOCKER RUN, where every @Testcontainers class skipped and the container-backed
  behaviour was never exercised at all. Check, in order:

    - Is the Docker daemon reachable?   docker ps
    - Are DOCKER_HOST and TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE exported for this shell?
      (Testcontainers does not read the docker CLI's context - a working \`docker ps\` proves
      nothing here, and within one JVM it caches the first failed probe.)
    - Has the VM wedged? Weeks of uptime have twice produced a daemon that answers \`docker ps\`
      while new containers cannot bind ports. \`colima restart\` fixed both.

  If the extra skips are legitimate for this tier, say so deliberately:
      ./mvnw test -Destate.max-skipped=$SKIPPED
MSG
  exit 1
fi

echo "[skip-guard] $SKIPPED skipped, baseline $MAX - OK"
