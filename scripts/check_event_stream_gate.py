#!/usr/bin/env python3
"""Gate guard for the EvenSteven event stream runtime master switch (#624 HOLD).

Fails when the gate-decision path still consults a build-type term
(BuildConfig / debugBuild / isDebugBuild): the HOLD ruling is one app, one
build - the runtime master switch (pref debugEventStreamEnabled, OFF by
default) is the single source of truth, so no gate file may reference the
build variant.

Gate files scanned (the enable decision lives here):
  app/.../diagnostics/EvenStevenCallEventStream.kt   (EvenStevenEventStreamGate)
  app/.../diagnostics/EvenStevenEvents.kt           (gateProvider / setEnabled seam)
  app/.../service/UnifiedCallCoordinator.kt         (per-emission gate consults)
  app/.../data/SettingsRepository.kt               (master-switch setter seam)
  app/.../remote/RemoteControlSessionManager.kt     (session auto-enable/auto-off)

Findings: path:line: rule: message
Exit: 0 clean, 1 findings, 2 usage/error.
"""

from __future__ import annotations

import sys
from pathlib import Path

GATE_FILES = (
    "app/src/main/java/org/evensteven/phone/diagnostics/EvenStevenCallEventStream.kt",
    "app/src/main/java/org/evensteven/phone/diagnostics/EvenStevenEvents.kt",
    "app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt",
    "app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt",
    "app/src/remoteControlFull/java/org/evensteven/phone/remote/RemoteControlSessionManager.kt",
    "app/src/main/java/org/evensteven/phone/diagnostics/InCallEventSites.kt",
    "feature-api/src/remoteControlFull/kotlin/org/evensteven/remotecontrol/EvenStevenEventRingBuffer.kt",
)

BUILD_TYPE_TOKENS = ("BuildConfig", "debugBuild", "isDebugBuild", "DEBUG_BUILD")


def check(root: Path) -> list[str]:
    findings: list[str] = []
    for rel in GATE_FILES:
        p = root / rel
        if not p.is_file():
            findings.append(f"{rel}: gate file missing")
            continue
        text = p.read_text(encoding="utf-8")
        for i, line in enumerate(text.splitlines(), 1):
            for token in BUILD_TYPE_TOKENS:
                if token in line:
                    findings.append(f"{rel}:{i}: build-type-token: gate path still references {token!r}; the runtime master switch must be the only gate term")
                    break
    return findings


def main(argv: list[str] | None = None) -> int:
    parser = __import__("argparse").ArgumentParser(description=__doc__)
    parser.add_argument("--root", default=".", help="Repository root to check (default: .)")
    args = parser.parse_args(argv)
    root = Path(args.root)
    if not root.is_dir():
        print(f"error: root does not exist: {root}", file=sys.stderr)
        return 2
    findings = check(root)
    for finding in findings:
        print(finding)
    if findings:
        print(f"{len(findings)} event-stream gate finding(s)", file=sys.stderr)
        return 1
    print("event-stream gate: clean (runtime master switch only, no build-type term)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
