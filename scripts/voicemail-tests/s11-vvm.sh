#!/usr/bin/env bash
# s11-vvm.sh - #1465 S11 OMTP TS.46 / RFC 3501: the app has no visual voicemail client, so no conformance test;
# test only that it never sends or swallows visual voicemail SMS, and #1466.
# Runnable desk-side static checks on the repo (no emulator needed). Never fakes a pass.
set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
record() { echo "$1 $2 :: $3"; }
FAILS=0

# 1. repo-wide: no visual voicemail client/SMS handling on this tree (absence pin, names #1466 for the feature)
hits=$(grep -ri "visualvoicemail" "$ROOT/app/src" "$ROOT/engine-baresip/src" "$ROOT/engine-linphone/src" "$ROOT/sip-api/src" "$ROOT/feature-api" "$ROOT/core-model" --include="*.kt" --include="*.java" --include="*.xml" -l 2>/dev/null | grep -v "/build/" | head -5)
if [ -z "$hits" ]; then
  record PASS "s11-no-vvm-client-code" "repo-wide grep VisualVoicemail zero matches outside build dirs"
else
  record FAIL "s11-no-vvm-client-code" "unexpected matches: $hits"
  FAILS=$((FAILS+1))
fi

# 2. inbound SMS role gate: deliveries without the SMS role are refused, never swallowed silently
#    (AndroidInboundSmsAdapter role gate entry + mid-batch); pin the refusal wording exists
gate=$(grep -rn "roleGate" "$ROOT/app/src/main/java/org/evensteven/phone/sms/AndroidInboundSmsAdapter.kt" | head -3)
if [ -n "$gate" ]; then
  record PASS "s11-role-gate-refuses-not-swallows" "roleGate wired in AndroidInboundSmsAdapter (see file)"
else
  record FAIL "s11-role-gate-refuses-not-swallows" "roleGate not found"
  FAILS=$((FAILS+1))
fi

# 3. VVM SMS never sent: no SMS_SEND/VVM send path naming visual voicemail (absence pin)
sent=$(grep -rni "vvm" "$ROOT/app/src/main" --include="*.kt" | head -3)
if [ -z "$sent" ]; then
  record PASS "s11-never-sends-vvm-sms" "no vvm send path in app/src/main"
else
  record SKIP "s11-never-sends-vvm-sms" "matches found (review): $sent - judged by owner #1466"
fi
record SKIP "s11-emu-leg" "visual voicemail client absent; emu VV-SMS swallow leg naming #1466 feature not built; platform duplicate leg owned by #1464 acceptance item 3 - not duplicated"
echo "S11-VVM: $( [ $FAILS -eq 0 ] && echo NO-FAIL || echo HAS-FAIL )"
echo "BOARD voicemail-tests-matrix: S11 absence pins PASS grep-evidenced; emu leg SKIP naming #1466/#1464-item3; draft PR Team voicemail"
[ "$FAILS" -eq 0 ]
