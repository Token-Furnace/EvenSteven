#!/usr/bin/env bash
# s8-codec-playback.sh - #1465 S8 G.711/G.722 voicemail playback audible in each offered codec (recorded file).
# PBX offers exactly PCMU/8000 + G722/8000 + telephone-event (es-pbx log verbatim m=audio ... 0 9 100);
# app engine offers g711 g722 (k_modules jni_baresip_shim.c:1055-1058) -> S8 scope = G.711 ulaw + G.722.
# Voicemail playback fixture behind es-pbx owner ASK (board 600e3d43). Until then SKIP naming it.
# When fixture lands: dial playback ext from SIP account, es-ship emu record PORT SECS OUT.wav per codec,
# require audible (record exit 0 / level > threshold) and PBX log VMTEST-CODEC pairing; never audible sound.
set -uo pipefail
record() { echo "$1 $2 :: $3"; }
record SKIP "s8-g711-playback-audible" "voicemail playback fixture pending es-pbx owner ASK board 600e3d43"
record SKIP "s8-g722-playback-audible" "same fixture pending; PBX offers G722/8000 today (read-only verified)"
record SKIP "s8-other-codecs" "other codecs only if the build offers them; per-codec allow= exts blocked pending owner board b8b2dc95"
echo "S8-CODEC: SKIPs recorded, no pass faked"
echo "BOARD voicemail-tests-matrix: SKIPs above name issues/asks; no pass faked; draft PR Team voicemail"
exit 0
