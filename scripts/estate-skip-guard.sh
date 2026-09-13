#!/usr/bin/env bash
# The green-that-isn't guard.
#
# Twice in one session an estate run reported "Tests run: 1839, Failures: 0, Errors: 0" while
# SILENTLY SKIPPING 205 extra classes: a wedged Docker VM meant every @Testcontainers class
# skipped and only four erred outright. Read the first two numbers and that is a passing build.
# The signature was documented in docs/project/process/estate-gate.md §9 - which means catching it
# depended on a human remembering to look at a number that was not the number they were
# looking for.
#
# So it asserts. Skips above the known baseline fail the build, and the message says what the
# usual cause is. A control that only works when someone remembers it is not a control.
#
# Baseline: the deliberate skips declared in estate-baseline.env. Override for a separate tier:
#   ./mvnw test -Destate.max-skipped=N
#
# THE DENOMINATOR MUST BE THIS RUN. Surefire never deletes stale reports, so a renamed or
# removed class leaves its old XML behind and this script would sum both - which is precisely
# how it refused a green build after the package rename. The pom clears the reports directory
# at process-test-classes so the count here is true rather than approximately true. A guard
# reading the wrong denominator is the failure it was written to catch, wearing its uniform.
set -uo pipefail

REPORTS="${1:-target/surefire-reports}"
MAX="${2:-}"
TEST_FILTER="${3:-}"
EXPECTED_TOTAL="${4:-}"

# The baselines live in a file, NOT in pom.xml, so that bumping them is not a tier-3 change
# (estate-baseline.env explains why at length). An argument still wins when it is a real value:
# Maven substitutes a command-line -Destate.max-skipped=N into the plugin argument even with no
# property declared in the pom, and leaves the literal ${...} placeholder when there is none.
# So "unset" here means empty OR the unsubstituted placeholder, and both fall back to the file.
BASELINE="$(dirname "$0")/estate-baseline.env"
unset_or_placeholder() {
  case "${1:-}" in
    ''|'${'*'}') return 0 ;;
    *)           return 1 ;;
  esac
}

if [ -f "$BASELINE" ]; then
  # shellcheck disable=SC1090
  . "$BASELINE"
fi

if unset_or_placeholder "$MAX"; then
  MAX="${ESTATE_MAX_SKIPPED:-5}"
fi
if unset_or_placeholder "$EXPECTED_TOTAL"; then
  EXPECTED_TOTAL="${ESTATE_EXPECTED_TESTS:-}"
fi

# A targeted run (-Dtest=Foo) does not execute the full estate, so comparing its count with
# the full baseline would be meaningless. Guard the estate, not the inner
# loop. (Maven renders an unset property as the literal placeholder.)
if [ -n "$TEST_FILTER" ] && [ "$TEST_FILTER" != '${test}' ]; then
  echo "[skip-guard] targeted run (-Dtest=$TEST_FILTER) - the estate guard does not apply"
  exit 0
fi

if [ ! -d "$REPORTS" ]; then
  echo "[skip-guard] REFUSING: no surefire reports at $REPORTS" >&2
  exit 1
fi

# Count actual testcase/skipped elements, not suite attributes. Surefire can write all seven
# inherited nested cases in BeanArrivalHarnessTest while its suite header says four. A proper
# XML reader also ignores markup inside captured output. Java is already required by this build;
# source-file launch avoids adding a Python/runtime dependency to the release gate.
JAVA_BIN=java
if [ -n "${JAVA_HOME:-}" ]; then JAVA_BIN="$JAVA_HOME/bin/java"; fi
if ! COUNTS=$("$JAVA_BIN" "$(dirname "$0")/EstateReportCounts.java" "$REPORTS"); then
  echo "[skip-guard] REFUSING: JUnit reports could not be counted" >&2
  exit 1
fi
read -r TOTAL SKIPPED FAILURES ERRORS <<< "$COUNTS"
if [ "$FAILURES" -gt 0 ] || [ "$ERRORS" -gt 0 ]; then
  echo "[skip-guard] REFUSING: $FAILURES failures and $ERRORS errors in case records" >&2
  exit 1
fi

# THE TOTAL, not only the skips. "1844 with 5 skipped" passes a skip check and so does "1200
# with 5 skipped" - a whole tier failing to run looks identical from the skip count alone. This
# assertion was impossible while stale reports contaminated the directory; it is possible now
# that the pom clears it, which is the second thing that fix bought.
if [ -n "${EXPECTED_TOTAL:-}" ] && [ "$EXPECTED_TOTAL" != '${estate.expected-tests}' ] && [ "$EXPECTED_TOTAL" != "0" ]; then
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
