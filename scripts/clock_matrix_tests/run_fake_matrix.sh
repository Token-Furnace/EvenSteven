#!/usr/bin/env bash
# run_fake_matrix.sh -- end-to-end fake-adb test for scripts/clock_matrix.sh.
#
# Run A (main proof): full default matrix against scripts/clock_matrix_tests/fake-adb.sh with a
#   fake es-remote. Package starts NOT installed, so clock_matrix.sh must
#   install the dummy APK through the fake. Expects:
#     exit 1 (red=1), 6 cells x 4 checks = 24 rows, the ONLY red row is
#     tls-probe FAIL on the -1year cell, final fake epoch == initial epoch,
#     date-sets.log has exactly 14 SETs (settable probe set+restore
#     + 5x(set+restore) + midcall(jump+restore)) with expected target epochs.
# Run B (ERROR path): single +141s cell, no es-remote on PATH. Expects
#   remote-ping ERROR, exit 1, restore verified.
# Run C (safety path): FAKE_ADB_BREAK_AFTER_N_SETS=3 breaks every date set
#   after the 3rd (probe set+restore and the +141s cell set succeed; the
#   +141s restore then fails, leaving the fake clock at the +141s target).
#   exit 2 (SAFETY ABORT), restore_verified=false in matrix.json, and a
#   MANUAL RESTORE hint in run.log -- i.e. the runner refuses to proceed.
#
# Usage: bash tests/run_fake_matrix.sh [results-base-dir]
#   default results-base-dir: ./clock-matrix-fake-results
# Exit 0 iff every assertion passes.

set -u
cd "$(dirname "$0")/../.." || exit 1
BASE="${1:-clock-matrix-fake-results}"
mkdir -p "$BASE/work"
DUMMY_APK="$BASE/work/es-debug-dummy.apk"
: > "$DUMMY_APK"
chmod +x scripts/clock_matrix_tests/fake-adb.sh scripts/clock_matrix_tests/fake-es-remote.sh scripts/clock_matrix.sh

failures=0
note() { printf 'TEST: %s\n' "$*"; }
assert_eq() { # desc expected actual
  if [ "$2" = "$3" ]; then note "PASS assert: $1 (=$3)";
  else note "FAIL assert: $1 expected=[$2] actual=[$3]"; failures=$((failures+1)); fi
}
assert_contains() { # desc needle file
  if grep -qF -- "$2" "$3" 2>/dev/null; then note "PASS assert: $1";
  else note "FAIL assert: $1 (missing [$2] in $3)"; failures=$((failures+1)); fi
}

jget() { # jsonfile python-expr -> stdout
  python3 -c '
import json,sys
doc=json.load(open(sys.argv[1]))
print(eval(sys.argv[2]))
' "$1" "$2"
}

INITIAL=1766188800

# ---------------- Run A -----------------------------------------------------
note "Run A: full matrix via fake-adb + fake es-remote"
OUT_A="$BASE/run-a"
rm -rf "$OUT_A"
env -u ES_REMOTE_BIN FAKE_ADB_INITIAL_EPOCH="$INITIAL" \
  bash scripts/clock_matrix.sh --serial emulator-5554 \
    --fake-adb "$PWD/scripts/clock_matrix_tests/fake-adb.sh" \
    --apk "$DUMMY_APK" \
    --es-remote-bin "$PWD/scripts/clock_matrix_tests/fake-es-remote.sh" \
    --out-dir "$OUT_A" > "$BASE/run-a.stdout" 2>&1
rc_a=$?
cat "$BASE/run-a.stdout"
assert_eq "Run A exit code (red=1 -> 1)" "1" "$rc_a"
assert_eq "Run A total rows" "28" "$(jget "$OUT_A/matrix.json" "doc['counts']['total']")"
assert_eq "Run A PASS count" "27" "$(jget "$OUT_A/matrix.json" "doc['counts']['PASS']")"
assert_eq "Run A FAIL count" "1" "$(jget "$OUT_A/matrix.json" "doc['counts']['FAIL']")"
assert_eq "Run A ERROR count" "0" "$(jget "$OUT_A/matrix.json" "doc['counts']['ERROR']")"
assert_eq "Run A red count" "1" "$(jget "$OUT_A/matrix.json" "doc['counts']['red']")"
assert_eq "Run A cells" "7" "$(jget "$OUT_A/matrix.json" "len(doc['cells'])")"
assert_eq "Run A restore_verified" "true" "$(jget "$OUT_A/matrix.json" "doc['restore_verified']")"
assert_eq "Run A only red row is tls-probe/-1year" \
  "tls-probe:-1year:FAIL" \
  "$(jget "$OUT_A/matrix.json" "','.join(r['check']+':'+r['offset_label']+':'+r['status'] for r in doc['results'] if r['status']!='PASS')")"
assert_eq "Run A final fake epoch == initial" "$INITIAL" "$(cat "$OUT_A/fake-adb-state/epoch")"
sets_log="$OUT_A/fake-adb-state/date-sets.log"
cat "$sets_log"
assert_eq "Run A date SET count (probe + 6 cells*(set+restore) + jump+restore)" "16" "$(grep -c '^SET ' "$sets_log")"
assert_eq "Run A date FAIL count" "0" "$(grep -c '^FAIL ' "$sets_log" || true)"
# expected target epochs in order: probe(orig), then per matched offset pairs
#   +141s set, restore, -141s set, restore, +600s set, restore, +1day set,
#   restore, -1year set, restore, midcall jump(+600), restore
# first two entries are the settable probe (set to original, restore to original)
expected_epochs="1766188800 1766188800 1766188800 1766188800 1766188941 1766188800 1766188659 1766188800 1766189400 1766188800 1766275200 1766188800 1734652800 1766188800 1766189400 1766188800"
actual_epochs="$(sed -n 's/^SET .*epoch=\([0-9]*\).*/\1/p' "$sets_log" | tr '\n' ' ' | sed 's/ *$//')"
assert_eq "Run A date-set epoch sequence (offset set + restore each cell)" "$expected_epochs" "$actual_epochs"
assert_contains "Run A markdown has -1year tls FAIL row" "**FAIL**" "$OUT_A/matrix.md"
assert_contains "Run A run.log shows install" "installing" "$OUT_A/run.log"
assert_contains "Run A run.log shows midcall jump sequence" "jump_now" "$OUT_A/run.log"
assert_contains "Run A run.log shows restore verified lines" "restored original epoch verified" "$OUT_A/run.log"

# ---------------- Run B -----------------------------------------------------
note "Run B: +141s only, es-remote missing -> remote-ping ERROR"
OUT_B="$BASE/run-b"
rm -rf "$OUT_B"
env -u ES_REMOTE_BIN PATH="/usr/bin:/bin" FAKE_ADB_PREINSTALLED=1 FAKE_ADB_INITIAL_EPOCH="$INITIAL" \
  bash scripts/clock_matrix.sh --serial emulator-5554 \
    --fake-adb "$PWD/scripts/clock_matrix_tests/fake-adb.sh" \
    --offsets "141" --offset-labels "+141s" \
    --es-remote-bin "definitely-not-a-real-es-remote-binary" \
    --out-dir "$OUT_B" > "$BASE/run-b.stdout" 2>&1
rc_b=$?
cat "$BASE/run-b.stdout"
assert_eq "Run B exit code (red=1 -> 1)" "1" "$rc_b"
assert_eq "Run B remote-ping status" "ERROR" \
  "$(jget "$OUT_B/matrix.json" "[r['status'] for r in doc['results'] if r['check']=='remote-ping'][0]")"
assert_eq "Run B sip-register status" "PASS" \
  "$(jget "$OUT_B/matrix.json" "[r['status'] for r in doc['results'] if r['check']=='sip-register' and r['kind']=='offset'][0]")"
assert_eq "Run B restore_verified" "true" "$(jget "$OUT_B/matrix.json" "doc['restore_verified']")"
assert_eq "Run B final fake epoch == initial" "$INITIAL" "$(cat "$OUT_B/fake-adb-state/epoch")"

# ---------------- Run C -----------------------------------------------------
note "Run C: restore breaks after 3rd date set -> SAFETY ABORT exit 2"
OUT_C="$BASE/run-c"
rm -rf "$OUT_C"
env -u ES_REMOTE_BIN FAKE_ADB_BREAK_AFTER_N_SETS=3 FAKE_ADB_PREINSTALLED=1 FAKE_ADB_INITIAL_EPOCH="$INITIAL" \
  bash scripts/clock_matrix.sh --serial emulator-5554 \
    --fake-adb "$PWD/scripts/clock_matrix_tests/fake-adb.sh" \
    --offsets "141" --offset-labels "+141s" \
    --es-remote-bin "$PWD/scripts/clock_matrix_tests/fake-es-remote.sh" \
    --out-dir "$OUT_C" > "$BASE/run-c.stdout" 2>&1
rc_c=$?
cat "$BASE/run-c.stdout"
assert_eq "Run C exit code (safety abort -> 2)" "2" "$rc_c"
assert_eq "Run C restore_verified" "false" "$(jget "$OUT_C/matrix.json" "doc['restore_verified']")"
assert_contains "Run C aborted reason recorded" "restore FAILED after cell +141s" "$OUT_C/matrix.json"
assert_contains "Run C stdout shows SAFETY ABORT" "SAFETY ABORT" "$BASE/run-c.stdout"
assert_contains "Run C manual restore hint printed" "MANUAL RESTORE" "$BASE/run-c.stdout"
assert_eq "Run C fake clock left at +141s target (proves abort actually stopped on a moved clock)" "1766188941" "$(cat "$OUT_C/fake-adb-state/epoch")"
assert_eq "Run C recorded the +141s cell checks before aborting" "4" "$(jget "$OUT_C/matrix.json" "doc['counts']['total']")"

# ---------------- Run D -----------------------------------------------------
note "Run D: fake adb enforces root before date set (prereq sequence proof)"
STATE_D="$BASE/run-d-state"
rm -rf "$STATE_D"
d_out1="$(FAKE_ADB_STATE_DIR="$STATE_D" FAKE_ADB_INITIAL_EPOCH="$INITIAL" scripts/clock_matrix_tests/fake-adb.sh -s emulator-5554 shell date 122000002025.00 2>&1)"; d_rc1=$?
assert_eq "Run D date set without adb root refused (rc=1)" "1" "$d_rc1"
case "$d_out1" in *"Permission denied"*) note "PASS assert: Run D refusal says Permission denied";; *) note "FAIL assert: Run D refusal output [$d_out1]"; failures=$((failures+1));; esac
d_root="$(FAKE_ADB_STATE_DIR="$STATE_D" scripts/clock_matrix_tests/fake-adb.sh -s emulator-5554 root 2>&1)"
d_out2="$(FAKE_ADB_STATE_DIR="$STATE_D" scripts/clock_matrix_tests/fake-adb.sh -s emulator-5554 shell date 122000022025.21 2>&1)"; d_rc2=$?
assert_eq "Run D date set after adb root accepted (rc=0)" "0" "$d_rc2"
case "$d_root" in *"restarting adbd as root"*) note "PASS assert: Run D adb root output";; *) note "FAIL assert: Run D root output [$d_root]"; failures=$((failures+1));; esac
case "$d_out2" in "") note "FAIL assert: Run D date set output empty"; failures=$((failures+1));; *) note "PASS assert: Run D date set echoes new date";; esac
d_epoch="$(FAKE_ADB_STATE_DIR="$STATE_D" scripts/clock_matrix_tests/fake-adb.sh -s emulator-5554 shell date +%s 2>&1)"
assert_eq "Run D epoch after root+set = initial+141" "1766188941" "$d_epoch"
assert_contains "Run D refusal reason recorded in date-sets.log" "reason=not-rooted" "$STATE_D/date-sets.log"

# ---------------- Run E -----------------------------------------------------
note "Run E: silent restore failure (rc=0, epoch unchanged) -> readback must abort exit 2"
OUT_E="$BASE/run-e"
rm -rf "$OUT_E"
env -u ES_REMOTE_BIN FAKE_ADB_SILENT_RESTORE_FAIL_AFTER=2 FAKE_ADB_PREINSTALLED=1 FAKE_ADB_INITIAL_EPOCH="$INITIAL" \
  bash scripts/clock_matrix.sh --serial emulator-5554 \
    --fake-adb "$PWD/scripts/clock_matrix_tests/fake-adb.sh" \
    --offsets "141" --offset-labels "+141s" \
    --es-remote-bin "$PWD/scripts/clock_matrix_tests/fake-es-remote.sh" \
    --out-dir "$OUT_E" > "$BASE/run-e.stdout" 2>&1
rc_e=$?
cat "$BASE/run-e.stdout"
assert_eq "Run E exit code (silent restore failure -> safety abort 2)" "2" "$rc_e"
assert_eq "Run E restore_verified" "false" "$(jget "$OUT_E/matrix.json" "doc['restore_verified']")"
assert_eq "Run E fake clock left at +141s target (readback caught silent failure)" "1766188941" "$(cat "$OUT_E/fake-adb-state/epoch")"
assert_contains "Run E recorded a silent-fail set" "SET-SILENT-FAIL" "$OUT_E/fake-adb-state/date-sets.log"

note "failures=$failures"
if [ "$failures" -eq 0 ]; then
  note "ALL ASSERTIONS PASSED"
  exit 0
fi
note "SOME ASSERTIONS FAILED"
exit 1
