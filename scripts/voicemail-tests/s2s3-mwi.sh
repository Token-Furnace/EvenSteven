#!/usr/bin/env bash
# s2s3-mwi.sh - #1465 S2 (RFC 6665+3842 SUBSCRIBE/immediate NOTIFY/refresh/423/489/terminated, no retry loop)
# and S3 (unsolicited NOTIFY only when configured; wrong sender never sets indicator; strict client 481).
# MWI is NOT BUILT on main (#1463; grep Message-Summary zero matches) -> app legs SKIP naming #1463.
# PBX-side fixtures behind the es-pbx owner ASK (board 600e3d43). Until then every leg SKIPs naming that ask.
# Never fakes a pass; a SKIP is recorded, never PASS.
set -uo pipefail
record() { echo "$1 $2 :: $3"; }
ASK="es-pbx owner ASK board 600e3d43"

record SKIP "s2-subscribe-immediate-notify" "app MWI not built (#1463); PBX fixture pending $ASK"
record SKIP "s2-refresh-423-489-terminated" "app MWI not built (#1463); PBX fixture pending $ASK"
record SKIP "s2-no-retry-loop" "app MWI not built (#1463); assert no retry storm only once fixture exists"
record SKIP "s3-unsolicited-only-when-configured" "app MWI not built (#1463); PBX fixture pending $ASK"
record SKIP "s3-wrong-sender-never-sets" "app MWI not built (#1463); PBX fixture pending $ASK"
record SKIP "s3-strict-481" "app MWI not built (#1463); PBX fixture pending $ASK"
echo "S2S3-MWI: SKIPs recorded, no pass faked"
echo "BOARD voicemail-tests-matrix: SKIPs above name issues/asks; no pass faked; draft PR Team voicemail"
exit 0

# Procedure when the owner fixtures land (per ASK 600e3d43), asserted, never faked:
#  S2: SIP account subscribed to message-summary -> PBX NOTIFY immediate with conforming RFC3842 body
#      (Messages-Waiting yes/no, Voice-Message new/old (urgent new/urgent old)); refresh re-SUBSCRIBE
#      before expiry; 423 Expires-too-brief answered with Min-Expires; 489 Bad Event quiet; terminated
#      reasons (noresource/probation/giveup) end subscription exactly once; count NOTIFYs per change <= 1
#      and no retry storm (log grep retry lines == 0 after a 489/423).
#  S3: unsolicited NOTIFY from wrong sender -> indicator unchanged (log has no set line); strict client
#      answers 481 to a NOTIFY with no dialog; configured-sender unsolicited accepted only when configured.
