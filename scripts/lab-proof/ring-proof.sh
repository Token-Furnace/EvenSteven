#!/usr/bin/env bash
# ring-proof.sh - #844 per-account ring proof on one emulator (debug/lab APK).
#
# One command, fully self-contained: a local SIP/TCP registrar is reached by
# the app through `adb reverse`, two dummy fixture accounts are staged with
# the debug SIP fixture, and each account gets a real incoming INVITE while
# the driver reads the app's own ring_decision logcat lines.
#
# Usage:
#   SERIAL=emulator-5598 scripts/lab-proof/ring-proof.sh
#   SERIAL=emulator-5598 scripts/lab-proof/ring-proof.sh --apk from-builder/emulator-x86_64.apk
#   scripts/lab-proof/ring-proof.sh --serial emulator-5598 --timeout 45
#
# Options (all optional): --apk FILE (sha256 check only, never installs),
# --port N (host SIP port, default 15060), --timeout S (per ring decision,
# default 30), --keep (do not restore the ring settings), --skip-build-line.
#
# Requirements: adb on PATH (ADB overrides), the debug-lab APK already
# installed on the emulator, and the emulator reachable by its serial.
# The signer rules forbid adb install here: use the deploy command.
#
# Exit: 0 PASS, 1 a check failed, 2 setup/precondition failed.
set -euo pipefail
exec python3 "$(dirname "$0")/ring_proof.py" "$@"
