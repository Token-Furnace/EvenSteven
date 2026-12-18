# :core-routing — dependency direction

Deterministic call routing lives in the pure-JVM `:core-routing` module
(issue #14). It depends only on `:core-model`; it must not import Android,
Compose, or any SIP SDK types. `scripts/check_routing_boundary.py` (run in
CI, with mutation-tested cases in `scripts/test_check_routing_boundary.py`)
fails if that boundary regresses.

Direction:

- `:core-routing` → `:core-model` only (line descriptors, call records).
- `:app` → `:core-routing`: `UnifiedCallCoordinator` and call-intent UI
  consume `CallRouter` / `SipTarget` / `RoutingPolicyEngine`.
- Android emergency detection is injected: `:core-routing` defines the
  `EmergencyNumberDetector` interface; the app-side
  `AndroidEmergencyDetector` (in `app/.../routing/`) implements it with
  Android APIs and is passed in by the coordinator. Routing stays
  deterministic and unit-testable without Android or a SIP SDK.

Tests: `CallRouterTest`, `CallRouterStressTest`, and `SipTargetTest` live
in `:core-routing`'s own test source set and run under `:core-routing:test`
in CI — pure JVM, no Android SDK or SIP SDK (explicit-SIM and
unsupported-route cases included).

Data/upgrade path: legacy SIM storage keys keep resolving through
`RoutingInputs` (unique-match only, no silent rebind to another line), so
existing user data and the one-app upgrade path are preserved by the move.

Prerequisite/related PRs: #258 (extract `:core-routing`), #195
(routing-boundary checker), #302 (move explicit SIM matcher into
`:core-routing`), #242 (legacy `sim:` key resolution in `findSim`).
