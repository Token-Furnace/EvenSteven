#!/usr/bin/env bash
# s9s10-pdu.sh - #1465 S9 (TS 23.038 DCS groups 1100/1101/1110 set/clear; discard group leaves no inbox message)
# and S10 (TS 23.040 UDH 0x01 TP-PID return call; count 0,4,255; UDH overrides DCS).
# Emu PDU injection method (?): `emu sms pdu HEX` verb exists but delivery NOT verified (see README method report);
# `sms send` text delivery verified. Until a delivery-verified PDU vector exists these legs SKIP naming the
# method gap (owner: emu infra); app-side strict-parse pins exist (AndroidInboundSmsAdapter.kt:218-284:
# MTI must DELIVER, PID=0, TP-SCTS mandatory) and are asserted by unit tests in-repo, not duplicated here.
# SIM MWI feature not built (#1464) -> indicator legs SKIP naming #1464; platform notification-duplicate leg
# belongs to #1464 acceptance item 3 - not duplicated.
set -uo pipefail
record() { echo "$1 $2 :: $3"; }
record SKIP "s9-dcs-1100-set-clear" "PDU injection delivery unverified method-gap emu-infra; indicator feature #1464 not built"
record SKIP "s9-dcs-1101-1110-discard-no-inbox" "PDU injection delivery unverified method-gap; discard-group inbox check needs platform MWI #1464"
record SKIP "s10-udh-concat-count-0-4-255" "PDU injection delivery unverified method-gap; counts 0/4/255 UDH legs"
record SKIP "s10-tp-pid-return-call" "PDU injection delivery unverified method-gap; TP-PID return-call leg"
record SKIP "s10-udh-overrides-dcs" "PDU injection delivery unverified method-gap; UDH-overrides-DCS leg"
echo "S9S10-PDU: SKIPs recorded, no pass faked"
echo "BOARD voicemail-tests-matrix: SKIPs above name issues/asks; no pass faked; draft PR Team voicemail"
exit 0
