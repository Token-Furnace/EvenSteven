# :core-model — dependency direction

Shared calling/messaging models live in the pure-JVM `:core-model` module
(issue #11). It is a plain `java-library` with no dependencies: no Android,
AndroidX, Compose, app `R`, or SIP-engine types. Presentation labels,
Android resources, and Compose annotations stay in the presentation layer
(`:app`); enums moved here are de-resourced (no `@StringRes` label), with
labels resolved app-side (#20 slice 2: the enum carries a stable `labelKey`,
the app resolver maps it to the string resource).

Direction (consumers → `:core-model`):

- `:app` → `:core-model`
- `:core-routing` → `:core-model`
- `:core-messaging` → `:core-model`
- `:data` → `:core-model`
- `:sip-api` → `:core-model`

Nothing in `:core-model` depends back on those modules. The boundary is
enforced lexically by `scripts/check_core_model.py` (with mutation-tested
cases in `scripts/test_core_model_boundary.py`, run in CI): source purity,
engine/app-package absence, build shape, anti-resurrection of moved types
in `app`'s model package, and persistence pins (storage-key prefixes/golden
keys and persisted-enum entry order).

What intentionally stays in `:app`: the app-side label resolvers that map a
de-resourced enum `labelKey` to the app `R` string (`model/LabelRes.kt`,
#20 slice 2; the old `labelRes`/`nameRes` extensions moved de-resourced into
their enum homes). The data shapes
formerly there — `SipAccount`/`AccountStatus` (#375),
`UnifiedCallInfo`/`SecondaryCallInfo`/`UnifiedCallState` (#369), the
`CallIdentity` cluster (#382), `resolveCallerName` (#383) and the
de-resourced enums (`CallPhase`, `AudioRoute`, `ProviderPreset`,
`MediaRelayPolicy`, `SignalingProxyType`) — all live in `:core-model`
with `@Immutable`/`@StringRes` dropped at the boundary. `SipAccount`
carries no `sipUri` member: that derivation needs the signaling-route
descriptor, so it is an app-side extension (`sip/SipAccountDisplay.kt`,
#362).

Data/upgrade path: `CallLineId` storage keys are versioned (`sim2:`)
with legacy `sim:` keys kept distinct and resolvable only when unique —
no silent upgrade or rebind. Account serialization preserves unknown
fields/policies across save/restart. The move itself changes no DB
schema, so existing user data and the one-app upgrade path are preserved.

Prerequisite/related PRs: #163 (extract `:core-model`), #278 (leaf enums +
`FavoriteContact`), #299 (`UnifiedCallRecord`/`DeviceContact`/
`ConferenceLeg`), #223 (SIM subscription matcher), #344 (de-resourced
enums slice 2), #357 (`SignalingProxyType`), #369 (`UnifiedCallInfo`
cluster), #375 (`SipAccount`/`AccountStatus`), #382 (`CallIdentity`
cluster), #383 (`resolveCallerName`).
