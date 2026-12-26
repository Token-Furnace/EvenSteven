# :telecom-sim — dependency direction

Cellular call policy that does not need Android lives in the pure-JVM
`:telecom-sim` module (issue #17). It is a plain `java-library` with no
Android, AndroidX, Compose, app `R`, Telecom framework, or SIP-engine
types.

Direction (consumers → `:telecom-sim`):

- `:app` → `:telecom-sim` (`implementation(project(":telecom-sim"))`)
- `:ui` may consume `:telecom-sim` types through the `:ui` seam
  allowlist (see `docs/UI-SPLIT.md`)

`:telecom-sim` itself depends only on:

- `:core-model`
- `:screening-core`

Nothing in `:telecom-sim` depends back on `:app`, `:ui`, or any engine
module, and the VoIP `ConnectionService` / VPN initialization stay out
of the cellular path by construction: no engine imports exist in the
module.

The boundary is enforced by `scripts/check_telecom_sim.py` (with
mutation-tested cases in `scripts/test_check_telecom_sim.py`, run via
the scripts unittest discover step in CI): source purity (no
`android.*` / AndroidX / `org.linphone.*` / app-layer imports in
`telecom-sim/src/main`), build shape, module wiring, and
anti-resurrection pins for every moved declaration (a moved type
reappearing in `:app`'s telecom package fails the check).
`:telecom-sim:test` also runs in CI.

## What moved, and what deliberately stayed in `:app`

Moved into `:telecom-sim` (package `org.evensteven.phone.telecom`):
caller-identity lookup guard, screening decision / duplicate guard /
respond-once core, cellular snapshot composer + calls snapshot, DTMF
policy, action target, in-call binding, call contacts, notification
identity, audio-assert policy, screening role action, call models,
phone-account chooser, audio-route / call-phase / call-selection /
presentation kernels, and the pure-JVM `Uri.decode` counterpart
(`UriDecoding`, pinned against real-device captures by the oracle gate
in `scripts/`).

Deliberately staying in `:app` as Android adapters (per
`scripts/check_telecom_sim.py`): `CellularCallManager`,
`DefaultDialerHelper`, and `EvenStevenInCallService` — they own Android
Telecom framework objects, activity/service lifecycles, and
repository/UI wiring that cannot live in a plain JVM module. Also
app-side today: `SipTelecomHelper` (VoIP bridging),
`ScreeningCallKey`, `ScreeningCallScreeningService`, and
`ScreeningRoleSnapshotSource`. Whether adapter-retention satisfies
issue #20-style/title scope for #17 is recorded as an open ruling on
issue #17; this page describes the split as built.

## Prerequisite PRs (merged)

From the issue record (slices 1–12 verified there; later slices per
`git log --grep '#17'`):

- #223: SIM matcher to `:core-model`
- #332: `CallerIdentityLookupGuard` + `:telecom-sim` module created
- #428: `CellularSnapshotComposer`
- #431: `CellularDtmf`
- #435: `CellularActionTarget`
- #436: `InCallBinding`
- #438: `CallContacts`
- #439: `ScreeningDuplicateGuard`
- #459: `ScreeningRespondOnce` (slice 9)
- #463: `screeningCallKey` (slice 10)
- #515: `CellularNotificationIdentity` (slice 11)
- #545: `CellularCallsSnapshot` (slice 12)
- #686 / #700: slice 23/24 pure kernels (`selectPrimaryCallIndex`,
  `noIdentityLabelPresentation`)
- #999 / #1011: `Uri.decode` oracle gate + slice 25 `decodeNumber`
  pure-JVM counterpart

## User data / upgrade path

The moves are source-level only: no `applicationId`, signing, storage
key, schema, or preference change. `:app` keeps
`namespace = org.evensteven.phone` and the same `applicationId`;
existing user data and the one-app upgrade path are preserved.
