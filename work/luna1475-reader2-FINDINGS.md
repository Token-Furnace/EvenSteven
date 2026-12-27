# #1475 reader batch follow-up

Implemented snapshot-captured emergency-number list reads and one cached platform emergency verdict per distinct history number. Batch emergency decisions preserve `AndroidEmergencyDetector` authority ordering; the live `isEmergencyNumber()` implementation is unchanged. Batch results now use `data.BuiltInNumberNameKey`/`builtInNumberNameKey`, with one null-line fallback per distinct number lacking a line-specific hit. Recents repository wiring was adjusted to consume these keys and preserve its existing generation/supersede check.

Policy/data-flow impact: development-only history-name lookup change; no new permission, SDK, role, store copy, or data destination. No contacts-provider or call-log access behavior changed. `PLAY-READINESS.md` release gates remain applicable; this change does not certify release readiness.

## Verification

- Requested CT350 command: initially failed at app compilation because the in-progress repository wiring used incompatible collection/key types; corrected the wiring and reran. Final outcome pending.
- Counting-fake regression evidence: not yet added; this remains a required gate.
