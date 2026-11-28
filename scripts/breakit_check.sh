#!/usr/bin/env bash
# SeatRush break-it check. Touches ONLY the seatrush_test database, never seatrush.
# Run from anywhere inside the repo:  ./scripts/breakit_check.sh
# Needs: docker compose up (container seatrush-mysql), mvn, no other Maven/app running.
#
# Phases:
#   A) fresh test DB -> run BookingConcurrencyTest            (expect PASS)
#   B) drop the PRIMARY KEY on seat_allocations -> run again  (expect FAIL: guard removed)
#   C) fresh test DB again -> run again                       (expect PASS: guard restored)

set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT" || exit 1

DB="seatrush_test"            # the ONLY database this script touches
CONTAINER="seatrush-mysql"
TEST="BookingConcurrencyTest"
OUT="$ROOT/loadtest/results"
TS="$(date +%Y%m%d-%H%M%S)"
REPORT="$OUT/breakit_report_$TS.md"
mkdir -p "$OUT"

mysql_root() { docker exec "$CONTAINER" mysql -uroot -proot "$@" 2>&1 | grep -v "Using a password"; }
mysql_app()  { docker exec "$CONTAINER" mysql -useatrush -pseatrush "$DB" "$@" 2>&1 | grep -v "Using a password"; }

reset_db() {
  mysql_root -e "DROP DATABASE IF EXISTS $DB; CREATE DATABASE $DB; GRANT ALL ON $DB.* TO 'seatrush'@'%'; FLUSH PRIVILEGES;"
}

run_test() {  # $1 = log file ; returns maven exit code
  ( cd "$ROOT/backend" && mvn -B test -Dtest="$TEST" ) > "$1" 2>&1
  return $?
}

summary() {   # $1 = log file
  grep -E "Tests run:|BUILD (SUCCESS|FAILURE)|ERROR\] +(Run|com\.seatrush)|Expecting|expected|but was|Round [0-9]+|double|duplicate|HELD|SOLD" "$1" | head -40
}

env_error() { # $1 = log file ; true if the run failed for environment reasons
  grep -qE "COMPILATION ERROR|Communications link failure|Access denied|Connection refused|Unknown database|Could not open file channel" "$1"
}

# --- pre-flight ---
if ! docker ps --format '{{.Names}}' | grep -qx "$CONTAINER"; then
  echo "Container $CONTAINER is not running. Run: docker compose up -d"; exit 1
fi
[ -f "$ROOT/backend/pom.xml" ] || { echo "backend/pom.xml not found"; exit 1; }
trap 'echo "Cleaning up: leaving $DB fresh."; reset_db >/dev/null 2>&1' EXIT

COMMIT="$(git rev-parse --short HEAD 2>/dev/null || echo unknown)"
DIRTY="$(git status --short 2>/dev/null | wc -l | tr -d ' ')"
JAVA_V="$(java -version 2>&1 | head -1)"
MVN_V="$(mvn -v 2>/dev/null | head -1)"

echo "== Phase A: fresh $DB, normal run (expect PASS) =="
reset_db
run_test "$OUT/breakit_A_$TS.log"; RC_A=$?
IDX_A="$(mysql_app -e 'SHOW INDEX FROM seat_allocations;')"
MYSQL_V="$(mysql_root -N -e 'SELECT VERSION();')"
echo "   maven exit code: $RC_A"

echo "== Phase B: drop PRIMARY KEY on seat_allocations, run again (expect FAIL) =="
ALTER_OUT="$(mysql_app -e 'ALTER TABLE seat_allocations DROP PRIMARY KEY, ADD INDEX tmp_ix (journey_id, seat_id, segment_index);')"
IDX_B="$(mysql_app -e 'SHOW INDEX FROM seat_allocations;')"
run_test "$OUT/breakit_B_$TS.log"; RC_B=$?
echo "   maven exit code: $RC_B"

echo "== Phase C: fresh $DB again, normal run (expect PASS) =="
reset_db
run_test "$OUT/breakit_C_$TS.log"; RC_C=$?
IDX_C="$(mysql_app -e 'SHOW INDEX FROM seat_allocations;')"
echo "   maven exit code: $RC_C"

# --- verdict ---
VERDICT="ALL GOOD: passes with the guard, fails without it, passes again after restore."
if env_error "$OUT/breakit_A_$TS.log" || env_error "$OUT/breakit_B_$TS.log" || env_error "$OUT/breakit_C_$TS.log"; then
  VERDICT="INCONCLUSIVE: an environment error appeared in a log (compile, connection, access or Maven lock). Fix that and rerun."
elif [ "$RC_A" -ne 0 ]; then
  VERDICT="PROBLEM: Phase A failed. The normal run is not green, so the break-it result means nothing yet."
elif [ -n "$ALTER_OUT" ] && echo "$ALTER_OUT" | grep -qi "error"; then
  VERDICT="INCONCLUSIVE: the ALTER TABLE in Phase B failed, so the guard was not removed: $ALTER_OUT"
elif [ "$RC_B" -eq 0 ]; then
  VERDICT="PROBLEM: the test still PASSED with the primary key removed. The test is not producing real contention (or something else enforces uniqueness)."
elif [ "$RC_C" -ne 0 ]; then
  VERDICT="PROBLEM: Phase C failed after restore. The database or code is not back to a healthy state."
fi

# --- report ---
{
  echo "# Break-it check report ($TS)"
  echo
  echo "- Commit: $COMMIT (uncommitted changes: $DIRTY)"
  echo "- Test class: $TEST on database $DB"
  echo "- $JAVA_V"
  echo "- $MVN_V"
  echo "- MySQL: $MYSQL_V"
  echo
  echo "## Verdict"
  echo "**$VERDICT**"
  echo
  echo "| Phase | Expectation | Maven exit code | Result |"
  echo "|---|---|---|---|"
  echo "| A normal | PASS (0) | $RC_A | $([ "$RC_A" -eq 0 ] && echo PASS || echo FAIL) |"
  echo "| B primary key dropped | FAIL (non-zero) | $RC_B | $([ "$RC_B" -eq 0 ] && echo PASS || echo FAIL) |"
  echo "| C restored | PASS (0) | $RC_C | $([ "$RC_C" -eq 0 ] && echo PASS || echo FAIL) |"
  echo
  echo "## Indexes on seat_allocations"
  echo "### A (before break)"; echo '```'; echo "$IDX_A"; echo '```'
  echo "### B (after ALTER, expect no PRIMARY, tmp_ix non-unique)"; echo '```'; echo "ALTER output: ${ALTER_OUT:-none}"; echo "$IDX_B"; echo '```'
  echo "### C (after restore, expect PRIMARY back, no tmp_ix)"; echo '```'; echo "$IDX_C"; echo '```'
  echo
  echo "## Key lines per phase"
  echo "### A"; echo '```'; summary "$OUT/breakit_A_$TS.log"; echo '```'
  echo "### B (look for 'expected' / 'but was' lines)"; echo '```'; summary "$OUT/breakit_B_$TS.log"; echo '```'
  echo "### C"; echo '```'; summary "$OUT/breakit_C_$TS.log"; echo '```'
  echo
  echo "Full logs: breakit_A_$TS.log, breakit_B_$TS.log, breakit_C_$TS.log in loadtest/results/"
} > "$REPORT"

echo
echo "VERDICT: $VERDICT"
echo "Report written to: $REPORT"
echo "Paste the report file's contents to Claude."