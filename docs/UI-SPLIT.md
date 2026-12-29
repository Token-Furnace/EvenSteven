# :ui — reusable main-screen UI module (#20)

`EvenSteven` issue #20 splits the reusable Compose screens and navigation out
of `MainActivity`. This document records what moved into the new `:ui` module,
what deliberately stayed in `:app`, the dependency direction both ways, the
prerequisite PRs, and the follow-up slices blocked by app-only couplings.

## What moved (presentation state, events and navigation)

`:ui` (Android library, package `org.evensteven.phone.ui`) owns the pure
presentation state, events and navigation extracted from `:app`'s ui package:

| File | Owns | Notes |
|---|---|---|
| `ui/src/main/java/org/evensteven/phone/ui/MainNavigationState.kt` | nav reducer `MainNavigationState`, `MainTab`, `RecentsFilter`, `PendingLinePick`, `MainFabAction`, `MainNavigationDefaults` | pure `copy(...)` transitions; import only `:core-model` |
| `ui/.../MainIntentRouting.kt` | `IncomingIntentEvent`, `MainIntentSnapshot`, `MainIntentRoute`, `MainIntentRouter` | pure stdlib routing precedence; `MainActivity.parseIntent` stays app-side and calls it |
| `ui/.../MainShellFeatureBoundaries.kt` | `MainShellPlan`, `MainShellFeatureBoundaries.plan(...)` | pure feature-boundary plan over nav state + dialog booleans |
| `ui/.../MainPermissionDecisions.kt` | `MainPermissionDecisions` | permission decisions (android.Manifest constants only) |
| `ui/.../contacts/ContactCardPresentation.kt` | contact-card presentation state/events (`ContactCardUiState`, `lineOptionsFor`, `from`) | pure; `ContactCardSheet` (app-side) consumes |
| `ui/.../contacts/ContactActions.kt` | card action events (`ContactActionMapping`) | pure event mapping |
| `ui/.../contacts/ContactDirectoryState.kt` | provider-derived contacts state | generation-gated permission/load/revoke |

Tests moved with their code (`ui/src/test/...`): `MainNavigationStateTest`,
`MainIntentRoutingTest`, `MainPermissionDecisionsTest`,
`ContactCardSheetBehaviorTest`, `ContactDirectoryStateTest`, plus
`UiBoundaryFakeProviderExercisesTest` (#20 acceptance exercises).

Visibility changed only where the app-side composition root needs the symbol
(`internal` -> public); bodies are byte-identical moves (`git mv` + visibility).

## Dependency direction

Consumers -> `:ui`:

- `:app` -> `:ui` (`implementation(project(":ui"))`, app/build.gradle.kts) —
  `MainActivity` (composition root) and the remaining app-side screens compose
  and wire the moved state/events/nav.
- `:ui` -> `:core-model` (`api`) plus `:feature-api` and `:telecom-sim`
  (`implementation`, ui/build.gradle.kts, slice 3) — no AndroidX/Compose
  beyond the library defaults, no engines.

Nothing in `:ui` depends back on `:app`; its only feature-module edges are
the slice-3 seam dependencies above. The boundary is
enforced lexically by `scripts/check_ui_module.py` (source purity: no app-only
package imports — `org.evensteven.phone.{diagnostics,service,remote,ring,sms,
i18n}`, no `org.evensteven.phone.R`/`EvenStevenApp`/`BuildConfig`, no
`org.evensteven.*` import outside `{phone.model, phone.ui}`, no SIP-SDK/engine
import or fully-qualified reference, indented imports included; resource-free
module; manifest declares no permissions/components; build shape: literal
`SEAM_PROJECTS` allowlist `:core-model`/`:feature-api`/`:telecom-sim` only, no dynamic `project()`/`apply(from:)`, no engine
artifact; wiring: settings include + app dependency; anti-resurrection of moved
declarations in app's ui package java and kotlin roots, nested included; presence
of every moved declaration in `:ui`; seam boundary checks 10-12: app-only FQ
token ban comment-stripped, seam/moved-decl anti-resurrection app-side incl.
`fun interface`, exact-FQ seam-symbol allowlist, `SEAM_PROJECTS =
:core-model/:feature-api/:telecom-sim`), with 44 mutation-tested cases in
`scripts/test_check_ui_module.py` (45 tests green incl. clean; run in CI next to
`scripts/check_ui_screens.py`, which keeps the previously extracted screens out
of `MainActivity`). Known residual (Gradle-blind, name-based): a renamed
app-side shadow copy of moved logic under a different name is not caught by the
guard; behavioral tests and review own that slice.

## What stayed in `:app` and why (audit gate)

The named screens themselves (`LinePickerDialog`, `ContactCardSheet`,
`LinesAndSettingsSheet` + settings sections, `EvenStevenMainScreen` chrome)
still reach app-only packages, so a clean module move does not exist for them
today; per the #20 audit gate they stay app-side until the blockers below move
down. Blocking edges (file:line at the extraction base `81a2417a`):

| Slice | Blockers (file:line) |
|---|---|
| `ui/components/LinePickerDialog.kt` | `R.string.*` shared with app-side dialpad/settings files (e.g. `sip_uri_needs_sip_line` used by `ui/dialpad/DialpadLineSelector.kt`, `section_sim_cards` by `ui/settings/SettingsLinesSections.kt`); `import org.evensteven.phone.R:41`; ~~`import org.evensteven.phone.diagnostics.EvenStevenEvents:42` (call `:283`)~~ RESOLVED on main before slice 4 by PR #784/#750 popup removal (merge `0f994ed62`, commit `c60789dff` deleted StrictRouteErrorDialog; row stale at slice-4 base — verified no diagnostics reference left in the file); ~~`labelRes` app-side extension `RegistrationState.labelRes` (`app/src/main/java/org/evensteven/phone/model/SipAccount.kt:40`) used at `:224`~~ RESOLVED slice 2 commits 78937ca0..7b46bd4c (de-resourced `RegistrationState.labelKey` in :core-model, app resolver `registrationStateLabelRes`, same strings/locales); `internal fun isolateLtr` (`ui/BidiText.kt:23`) imported `:50` |
| `ui/contacts/ContactCardSheet.kt` | `import org.evensteven.phone.R:72`; ~~`EvenStevenEvents.text` calls `:264,:274`~~ RESOLVED slice 4 commits 9da192a34..deeffb25b (sink seam `EvenStevenEventSinkSeam`, app impl `AppSeamEvenStevenEventSink`, call sites rewired to the injected `eventsSink`, verbatim kind/text/screen); ~~`RegistrationState.labelRes` app extension at `:352`~~ RESOLVED slice 2 commits 78937ca0..7b46bd4c (same de-resource as LinePickerDialog row); `ui.CallHistoryIndicator` (app-side, `R`-bound) `:74`; platform imports `:3-11`, inline effects `:194-204`, `:260` |
| `ui/settings/LinesAndSettingsSheet.kt` + settings sections | `val app = remember { EvenStevenApp.instance }` `:182` with ~20 direct `app.*` calls (`:184,:186-187,:338,:371,:375,:379,:381,:387,:395,:423,:425-426,:429,:587-612,:697,:700`) — STAYS (EvenStevenApp provider seam slice, next); ~~`SipForegroundService.start(context)` `:377`~~ RESOLVED slice 3 (seam `ForegroundServiceStarter`, app impl `AppSeamForegroundServiceStarter`, call sites rewired commits 108668b9+c7719e5b); ~~`RegisterRemoteControlHost(...)` import+call remain app-side composable~~ stays app-side (c) blocker #489 host registration `:246` call site kept, documented; app-only packages ~~`ring.*` (`AccountRingSettings` `:79` etc.)~~ RESOLVED slice 3 ring move 94ac6065 (model now `org.evensteven.phone.ui.ring`, imports rewired); ~~`service.*` `:82-85`~~ RESOLVED slice 3 except `SipEngineSettingsState` `:83` STAYS blocker (sip-api gate, next slice): `SipForegroundService`/`canUseFullScreenIntentCompat` behind seams 108668b9+c7719e5b, `shouldShowFsiExplainer` moved `ui.seam` 108668b9; ~~`remote.*` `:55`~~ partially RESOLVED slice 3: `RemoteControlIntegration` kill-switch FQ sites behind `RemoteControlKillSwitch`, `app.remoteControlSessionManager` behind `RemoteControlSessionSeam` (commits 5f30b248+c7719e5b); `RegisterRemoteControlHost` composable stays (c) blocker; ~~`sms.*` `:88-89`~~ RESOLVED slice 3 enum move add4f2d6 (`SmsRoleAction` now `org.evensteven.phone.ui.sms`, imports rewired; `SmsRoleSupportHolder` chrome-only sites stay blocker EvenStevenApp/launcher slice); ~~`diagnostics` `:87` EvenStevenEvents sink seam~~ RESOLVED slice 4 commits 9da192a34..deeffb25b (settings screens rewired to injected `eventsSink`; `import org.evensteven.phone.diagnostics.EvenStevenEvents` gone from settings screens); settings sections ~~import `ring`~~ RESOLVED 94ac6065 ~~`service` app types~~ partially RESOLVED (moonshine seam 108668b9+c7719e5b SettingsAppearanceSections; `SipEngineSettingsState` stays blocker) (`SettingsLinesSections.kt:63-65,69`, `SettingsRingDialogs.kt:36-38`, `SettingsSectionLogic.kt:21-22`) |
| `ui/MainActivity.kt` `EvenStevenMainScreen` chrome | app-repository collection `:258-279` via `EvenStevenApp.instance` (`:191,260`), 11 repositories (`settingsRepository` x32, `callCoordinator` x29, ...), `RegisterRemoteControlHost` `:440`, `SipForegroundService.start` `:586`, permission launchers `:476-532` (activity ownership stays app-side by acceptance) |

Follow-up slices (in dependency order): ~~de-resource the shared `labelRes` extensions or move them with their enums~~ DONE slice 2 commits 78937ca0..7b46bd4c (every shared-enum labelRes/nameRes extension de-resourced to a home-module `labelKey` + app resolver in `model/LabelRes.kt`; app-owned enums and local composable when-mappings stay); ~~extract `ring`/`service`/`remote`/`sms` app-only packages (or seam them behind provider interfaces) before the settings sheet can move~~ DONE slice 3 commits 94ac6065..c7719e5b (ring pure model moved into :ui `org.evensteven.phone.ui.ring`; service seams `ForegroundServiceStarter`/`CanUseFullScreenIntent`/`MoonshineBundledFlag`/`CallActionKeys`/`NotificationTargetSeam` + pure moves `shouldShowFsiExplainer`/`CallPlacementResult`/`NotificationTarget`; remote seams `RemoteControlKillSwitch`/`RemoteControlSessionSeam`; sms `SmsRoleAction` enum moved `org.evensteven.phone.ui.sms`; settings-screen call sites rewired to seam params injected at the composition root; guard checks 10-12 pin the boundary, 45 mutation tests green commit b0b27ebf); ~~move `EvenStevenEvents` emission behind a sink seam~~ DONE slice 4 commits 9da192a34..deeffb25b (sink seam `EvenStevenEventSinkSeam` in `:ui` `org.evensteven.phone.ui.seam` — press/text with EvenStevenEvents-identical defaults `incall`/`app` plus the live `dispatcher` val; app impl `AppSeamEvenStevenEventSink` in `appseam` delegating verbatim so kind/text/category and the master-switch gate are unchanged; every `ui/**` screen emission site rewired to the injected `eventsSink` param from the composition root, byte-identical args; app-side callers outside the screens keep direct calls; guard check 13 bans direct `EvenStevenEvents` references in migrated screens comment-stripped, `SEAM_ALLOWED_IMPORTS`/`SEAM_IFACES` extended, 6 mutation cases, 51 tests green commit deeffb25b); then move screens byte-identically into `:ui`. ~~Remaining diagnostics edges for the screen moves: incall screens still import `org.evensteven.phone.diagnostics.InCallEventSites` (InCallControlTile.kt:29, InCallActivity.kt:54, InCallScreen.kt:119) and `org.evensteven.phone.diagnostics.InCallTags` (InCallActivity.kt:55, InCallScreen.kt:120) — pure tag/helper symbols, next slice moves them (a) byte-identically or seams them.~~ DONE slice 5 commit f3c72ffd0 (InCallEventSites/InCallTags moved byte-identically into :ui `org.evensteven.phone.ui.incall`; the five diagnostics imports dropped as same-package redundant, call sites untouched; section below).

## Prerequisite PRs (merged)

- #206 `PixelControlTile` -> `InCallControlTile.kt`
- #308 Recents extracted into `ui/RecentsTab.kt`
- #470 FavoritesTab out of MainActivity
- #476 ContactsTab out of MainActivity
- #480 FavoriteEditorDialog into FavoritesTab.kt
- #575 loadDeviceContacts into ContactsTab.kt + boundary guard (combines #508 + #521)
- shell base closure `:shell` -> `:shell-ui` -> `:shell-settings` -> `:core-model`
  (standalone shell extraction; theme/preferences shared)

All verified merged via `gh api repos/Token-Furnace/EvenSteven/pulls/N` at
extraction time (state=closed merged=true).

### Slice PRs landed under #20 (all merged)

- #888 refactor(ui): #20 split reusable main-screen presentation state/events/nav into :ui module (2026-12-22)
- #892 refactor(#20 slice2): de-resource labelRes extensions to home-module labelKey + app resolvers (2026-12-22)
- #1090 refactor(#20 slice4): EvenStevenEvents emission behind EvenStevenEventSinkSeam (2026-12-24)
- #1243 refactor(#20 slice5): move InCallEventSites/InCallTags into :ui incall home (2026-12-24)
- #1252 refactor(#20 slice6): settings-family screens behind EvenStevenApp provider seams (2026-12-25)

## User data / upgrade path

No resource, `applicationId`, signing, storage-key, schema or preference change
is part of this slice: the moves are source-level only inside `:app`'s ui
package into `:ui`; `:app` keeps `namespace = org.evensteven.phone` and the
same `applicationId`, and nothing reads or writes user data differently.
Existing user data and the one-app upgrade path are preserved.

## Slice 2 — de-resource the shared labelRes extensions (commits 78937ca0..7b46bd4c)

Audit gate: option (i) (move the string resources into the owning module's
res) is impossible for every class-(a) item — the enum homes are plain JVM
java-library modules without res/ (`core-model`, `screening-core`,
`feature-api`, `:data`; `check_core_model.py` forbids `@StringRes`/`R.string`
there) and `:ui` is pinned resource-free by this guard (check 3). Moving the
app strings (19 locale dirs) would break `check_locale_parity.py`
cross-module rules. Decision: **(ii) de-resource** everywhere; strings stay in
`app/src/main/res` byte-identical, resolvers live in
`app/src/main/java/org/evensteven/phone/model/LabelRes.kt`.

| Item (enum home) | Old app-side extension | Moved de-resourced home artifact | App resolver | Call sites rewired |
|---|---|---|---|---|
| SipMediaEncryption (:core-model) | `labelRes` | `SipMediaEncryption.labelKey` | `sipMediaEncryptionLabelRes` | SettingsAccountDialogs:361,387 |
| MediaRelayPolicy (:core-model) | `labelRes` | `MediaRelayPolicy.labelKey` | `mediaRelayPolicyLabelRes` | SettingsAccountDialogs:447,477 |
| TurnRelayTransport (:core-model) | `labelRes` | `TurnRelayTransport.labelKey` | `turnRelayTransportLabelRes` | SettingsAccountDialogs:565 |
| ProviderPreset (:core-model) | `nameRes: Int?` | `ProviderPreset.nameKey: String?` (null = brand-name fallback preserved) | `providerPresetNameRes` | SettingsAccountDialogs:169-170,217-219 |
| RegistrationState (:core-model) | `labelRes` | `RegistrationState.labelKey` | `registrationStateLabelRes` | ContactCardSheet:369, DialpadLineSelector:247, LinePickerDialog:224, SettingsLinesSections:365, MessagesTab:139,393, UnifiedCallCoordinator:1043,1827,1870 |
| CallPhase (:core-model) | `labelRes` | `CallPhase.labelKey` | `callPhaseLabelRes` | InCallScreen:736,1683,1687 |
| AudioRoute (:core-model) | `labelRes` | `AudioRoute.labelKey` | `audioRouteLabelRes` | InCallScreen:1198,1566,1580 |
| CallerPresentation (:core-model) | `labelRes: Int?` (ALLOWED null) | `CallerPresentation.labelKey: String?` | `callerPresentationLabelRes` | CellularCallManager:796 |
| screening CallerPresentation (:screening-core) | `labelRes: Int?` (ALLOWED null; dead production, test-pinned) | `CallerPresentation.labelKey: String?` | `screeningCallerPresentationLabelRes` | tests only |
| CallLog ints (:data Presentation) | `callLogPresentationLabelRes(int)` | `Presentation.labelKey(int): String?` | `callLogLabelRes` | UnifiedCallLogRepository:740-742 (null fallback preserved) |
| CallDirection (:core-model) | `recentsDirectionWordRes` | `CallDirection.labelKey` | `callDirectionLabelRes` | RecentsTab:244, RecentsCallCardSheet:92 |
| CallOutcome (:core-model) | `recentsResultWordRes: Int?` (UNKNOWN null) | `CallOutcome.labelKey: String?` | `callOutcomeLabelRes` | RecentsTab:245-246, RecentsCallCardSheet:93,95 |
| FeatureAction (:feature-api) | `featureActionLabelRes` (private fun) | `FeatureAction.labelKey` | `featureActionLabelRes` | SettingsFeatureSections:58 |

Stays app-side (documented decisions): app-owned enums
(`RecentNameSourceLabel(@StringRes val stringId)` is an app-owned constructor
property, not a `*.labelRes`/`*.nameRes`/`*.wordRes` extension) and
local composable when-mappings (`VideoFailure`, `CallerSourceBadge`,
`SimEmptyReason`, `OptionalFeature` inline when, `ListTapBehavior`/
`DialpadCallButtonMode` pair lists, `LinePickerDialog` empty-state conditions)
— none is an extension on a shared enum, they move with their screens later.
Exhaustive resolvers fail loud (`else -> error`) on an unmapped key instead of
silently defaulting; nullable mappings keep null = no label. Resolver branches
reference `Enum.ENTRY.name`, so an entry rename breaks the resolver compile
instead of silently remapping. The two `CallerPresentation` vocabularies keep
separate resolvers (shared entry names ALLOWED/UNKNOWN/UNAVAILABLE must not
feed one table). Guard check 9 forbids app-side reintroduction (declaration,
usage, old-mapper calls) with 7 new mutation cases; scripts/test_check_ui_module.py
28 tests green (27 mutation + clean).

## Slice 3 — ring/service/remote/sms seams prerequisite (commits 94ac6065..c7719e5b)

Audit gate: the settings-sheet package edges classified (a) moved byte-identical
into :ui; (b) seamable edges got small provider interfaces in
`:ui` package `org.evensteven.phone.ui.seam` with app-side impls in
`app/src/main/java/org/evensteven/phone/appseam` (app keeps construction and
ownership; composition root injects); (c) ownership edges stay app-side with
documented blockers. Screens stay app-side until the remaining blockers move.

| Package edge | Class | Resolution (commit) |
|---|---|---|
| ring `AccountRingSettings`/`RingTone`/`RingAccountKeys`/`customToneLabel`/`RingPolicy` (KDoc) | (a) | byte-identical move into :ui `org.evensteven.phone.ui.ring` 94ac6065; `LabRingExpansion` stays app-side; app consumers rewired; test moved with code |
| service `SipForegroundService.start(context)` settings sites | (c) symbol | seam `ForegroundServiceStarter.startSipForegroundService(context)` 108668b9, impl `AppSeamForegroundServiceStarter`, call sites rewired c7719e5b |
| service `canUseFullScreenIntentCompat(context)` | (b) | seam `CanUseFullScreenIntent.canUse(context)` 108668b9 impl `AppSeamCanUseFullScreenIntent` |
| service `shouldShowFsiExplainer` | (a) | byte-identical move into :ui `ui.seam` 108668b9 (android.os.Build constant only, MainPermissionDecisions precedent) |
| service `moonshineEngineBundled()` | (b) | seam `MoonshineBundledFlag` 108668b9, flavor impls `AppSeamMoonshineStub` (stub=false/full=true source-set twins) |
| service `CallPlacementResult` | (a) | extracted own file `ui/CallPlacementResult.kt` 108668b9, public |
| service `CallActionReceiver` consts `ACTION_ANSWER(_WITH_VIDEO)` | (b) | seam `CallActionKeys` 108668b9 impl `AppSeamCallActionKeys`; receiver class stays app-side (manifest ownership); incall activity call sites stay app-side documented |
| service `notificationTarget` pure parser + `NotificationTarget` | (a)+(b) | `NotificationTarget` + pure `notificationTarget(id,transport,data)` moved public into :ui `ui.seam` 108668b9; `Intent.notificationTarget()` ext stays app-side behind seam `NotificationTargetSeam` impl `AppSeamNotificationTarget` |
| service `SipCallTransitions.isAudioOnlyProviderDomain` FQ (MessageServerRow) | (a) rewire | rewired to pure `org.evensteven.phone.model.AudioOnlyProviderPolicy.isAudioOnlyProviderDomain` c7719e5b (same policy, typealias home) |
| service `SipEngineSettingsState` | blocker | STAYS: drags sip-api enums outside allowlist; sip slice or typealias prerequisite next |
| remote `RemoteControlIntegration` kill-switch FQ sites | (c) glue | seam `RemoteControlKillSwitch.optIn/optOut` 5f30b248 impl `AppSeamRemoteControlKillSwitch` (runCatching kept inside impl), call sites rewired c7719e5b |
| remote `app.remoteControlSessionManager` settings sites | EvenStevenApp edge | seam `RemoteControlSessionSeam.indicatorState/enable/stopAll` 5f30b248 impl `AppSeamRemoteControlSession`, call sites rewired c7719e5b; remaining `app.remoteControlKeyStore.listKeys()` :599 stays EvenStevenApp blocker |
| remote `RegisterRemoteControlHost` composable | (c) | STAYS app-side blocker #489 host registration (activity/window ownership) all five sites documented |
| remote `RemoteControlIndicatorBanner`, `RemoteControlKeyLoader.isEnabled` chrome sites | (c) | chrome stays app-side by acceptance; direct app-package calls allowed app-side, documented |
| sms `SmsRoleAction` enum | (a) | byte-identical move into :ui `org.evensteven.phone.ui.sms` add4f2d6, imports/FQ rewired; `SmsRoleSupportHolder.decide` stays app-side (tests only) |
| sms `SmsRoleSupportHolder` screen sites | EvenStevenApp/launcher edge | STAYS blocker chrome (EvenStevenApp provider + launcher ownership slice next) |
| sms `CarrierSmsHistoryHolder` members | blocker | STAYS messages-slice blocker (19-member gateway deferred) |
| diagnostics `EvenStevenEvents.text` sites | blocker | STAYS sink-seam slice next (order per docs) |
| `EvenStevenApp.instance` ~20 app.* calls | blocker | STAYS EvenStevenApp provider seam slice next |

Boundary guard: checks 10-12 added (app-only FQ token ban comment-stripped,
seam/moved-decl anti-resurrection app-side incl. `fun interface` DECL_RE fix,
exact-FQ seam-symbol allowlist `SEAM_ALLOWED_IMPORTS`, `SEAM_PROJECTS =
:core-model/:feature-api/:telecom-sim`), commit b0b27ebf;
scripts/test_check_ui_module.py 45 tests green (44 mutation cases + clean);
stale counts in the guard paragraph above corrected here (34 before this
slice, docstring check list renumbered 1..12). Residuals: prefix-collision
allowlist gaps (`phone.modelX`/`phone.uix`) untouched, `ui/src/test` sources
unscanned, name-based shadow copies (docs residual stands).

## Slice 4 — EvenStevenEvents emission behind a sink seam (commits 9da192a34..deeffb25b)

Audit gate: the diagnostics edge on every `ui/**` screen is emission
(`EvenStevenEvents.press/.text/.dispatcher`); no site needs diagnostics app
state beyond the gate inside `EvenStevenEvents` itself, so the clean subset is
all of them — one-purpose sink seam `EvenStevenEventSinkSeam` in `:ui`
`org.evensteven.phone.ui.seam` mirroring slice-3 seams: `press(tag, before,
after, key, screen = "incall")`, `text(kind, text, screen = "app")` with the
EvenStevenEvents-identical defaults (census: every press site relies default
`incall`, every toast relies default `app`; the two explicit `screen =
InCallEventSites.SCREEN` overrides stay verbatim at InCallScreen status_line and
InCallActivity consent dialog) plus `val dispatcher` for the emission-decision
helpers (`InCallEventSites.pressTile/pressDtmf/textShown`). App-side impl
`AppSeamEvenStevenEventSink` (`appseam`) delegates verbatim to
`EvenStevenEvents`, so kind/text/category strings, sanitization and the
master-switch gate (`gateProvider` + `dispatcher.enabled`) are byte-identical;
screens take `eventsSink` injected at the composition root (MainActivity /
InCallActivity resolve the app-side impl). App-side callers outside the
screens keep direct calls (`EvenStevenApp` init/gate wiring,
`SettingsRepository.setDebugEventStreamEnabled`, `UnifiedCallCoordinator`
call-state/caption stream, `RemoteControlIntegration.pollEvents`,
`CaptionPipeline`). LinePickerDialog's stale diagnostics row was already
resolved on main by PR #784/#750 before this slice (merge `0f994ed62`).

Guard: check 13 bans direct `EvenStevenEvents` references in the migrated
screens (app ui package, comment-stripped token, import/FQ/simple/alias-with-
token covered); `SEAM_ALLOWED_IMPORTS` gains the seam interface's feature-api event
types, `SEAM_IFACES` pins `EvenStevenEventSinkSeam` anti-resurrection app-side;
scripts/test_check_ui_module.py 51 tests green (50 mutation cases + clean,
6 new sink-ban cases) commit deeffb25b. Residuals (adversarial seat2,
mutated-copy proven): string-concatenated `"EvenSteven" + "Events"`
construction, cross-file alias/helper outside the scanned roots, app-impl
hardwiring in screens (no EvenStevenEvents token), non-main source roots
(androidTest/test/testDebug/debug) and `.java` files evade the token scan
(docs residual stands: behavioral tests own that slice); `ui/src/test` sources
stay unscanned.

Fakes: `EvenStevenEventSinkSeamFakesTest` (`:ui` seam tests) drives a
hand-written `RecordingSink` through both branches of every member (default vs
explicit screens, optional press args present vs absent, dispatcher
enabled/disabled emit); `AppSeamEvenStevenEventSinkTest` (app) pins delegation
arg order/gate/master-switch/dispatcher identity/null returns (mutated-copy
proven: swapped before/after, gate bypass, new-dispatcher, synthesized non-null
and default-swap all fail). Open vacuity (seat2 mutation-proven green on
broken impls): sanitize-once is unobserved — double-sanitize and
sanitize-drop both pass all seam tests; add a sanitizer-observation case
before merge. Screen-level emission preservation rides the
composition-root injection: androidTest hosts pass `AppSeamEvenStevenEventSink`
so tile/thread hosts emit exactly as before; MainActivity's carrier-text
notify helper hardwires the impl object (guard-blind, semantics verbatim).

## Slice 5 — move InCallEventSites/InCallTags into :ui incall home (commit f3c72ffd0)

Audit gate: the last diagnostics edge left on the incall screens (follow-up
list above) is the tag/helper symbols themselves — `InCallEventSites`
(emission decisions, issue #489) and `InCallTags` (stable press-tag catalog,
issue #502 naming) are pure, app-only-free symbols, so option (a):
byte-identical move into :ui `org.evensteven.phone.ui.incall`, home file
`ui/src/main/java/org/evensteven/phone/ui/incall/InCallEventSites.kt`.
Changes vs the pre-move blob are exactly two lines: the package declaration
becomes `org.evensteven.phone.ui.incall`, and the `pressTile` KDoc link
`[org.evensteven.phone.ui.incall.PixelControlTile]` is dropped (cross-module
doc edge — `PixelControlTile` stays app-side internal in `InCallControlTile.kt`,
`:ui` cannot doc-link back into `:app`) reworded to plain "an in-call control
tile"; bodies/consts byte-identical otherwise. Test moved with its code
(`ui/src/test/.../incall/InCallEventSitesTest.kt`, package declaration only).

Import rewire: the five diagnostics
`InCallEventSites`/`InCallTags` imports
(InCallControlTile.kt:30, InCallActivity.kt:54-55, InCallScreen.kt:125-126 at
the slice-4 base) are dropped as same-package redundant — all three screens
declare `package org.evensteven.phone.ui.incall`, the class home package, so
Kotlin resolves the simple names unqualified across modules
(ContactCardSheet/contacts slice-3 same-package precedent). In-place 1:1
replaces were not used because same-package imports are redundant per Kotlin;
call sites are byte-untouched and only the import lines are deleted, so lines
after each import block shift by the removed count per file (documented
choice; source-presence pins in app tests use markers, not line numbers).

Guard: `MOVED` gains `incall/InCallEventSites.kt -> ("InCallEventSites",
"InCallTags")` (checks 7 anti-resurrection in app's ui package + 8 presence);
`SEAM_ALLOWED_IMPORTS` gains `org.evensteven.remotecontrol.EvenStevenTextDeduper`
(check 12 — the moved file imports it; EvenStevenEvent/EvenStevenEventDispatcher
were already allowlisted); `scripts/check_event_stream_gate.py` `GATE_FILES`
repointed to the :ui home (1 line, same index so its tests adapt);
7 new mutation cases in scripts/test_check_ui_module.py (resurrection flat
for both objects + nested for InCallEventSites, missing home declaration/
file, TextDeduper allowlist clean + prefix-collision fail). `python3 scripts/build_ui_catalog.py --check`
errors=0 (no partial cites InCallEventSites.kt; screen call-site anchors
untouched); check_dep_guard PASS, check_testtags clean;
scripts/test_check_ui_module.py 58 tests green (57 mutation cases + clean,
7 new slice-5 cases), scripts/test_check_event_stream_gate.py 6 green,
python3 scripts/check_ui_module.py --root . 0 violations.

## Slice 6 — settings-family EvenStevenApp provider-seam cut (commits ffb782653..92cf30c64)

Audit gate: the settings-sheet family still reached `EvenStevenApp.instance`
directly (`val app = remember { EvenStevenApp.instance }` plus fully-qualified
instance reads), the last app-coupling blocker named on the settings row. The
bounded cut kills every `EvenStevenApp` token in the settings family behind
narrow provider seams in `:ui` `org.evensteven.phone.ui.seam` mirroring the
slice-3/4 seam pattern: seam interfaces with pure/primitive signatures (no
app-only types, `AppSettings` (:data) forbidden — narrow flows/writer funs
instead), app-side impl objects `AppSeam*` in `appseam` reading
`EvenStevenApp.instance` inside the impl, screens receive seams as params
injected at the composition root (MainActivity passes impls at the sheet
invocation, trailing named args after `eventsSink`), rows receive seams as
params from the sheet.

Census re-verified on the slice-5 tree before editing (slice-5 ship tip `8a127c230`
over slice-4 base `b99ab81ce`): every count matched the audit design exactly —
LinesAndSettingsSheet 32 sites (30 `app.*` + 2 instance), MailboxRow 10,
VoipMsDidRow 7, MessageServerRow 7, VoipMsTokenRow 7, SettingsBackupUi 7
instance sites (4x `SettingsBackupManager.forApp` inside) plus the static
`restartServices` call, LineStoreNotice 5 derefs plus the `app: EvenStevenApp`
param, SettingsSpamListsSection 1 instance read plus 14 `store.*` ops. Delta:
the audit names 9 family files but enumerates 8 with sites; the tree census
found exactly those 8 settings files with EvenStevenApp sites (no ninth),
counts as above.

Seams (9 interfaces, pure signatures only): SipAccountSeam, ProviderMessagesSeam,
SettingsSeam (narrow writer funs with primitive args; enum entry names resolved
app-side), PushUiSeam (pushUiDelegate ops + lifecycle startOrUpdate +
distributor discovery + WebPush keys + ntfy token, runtime state mirrored as
SeamPushRuntimeState so the screen keeps reading connected/statusDetail/
endpointUrl fields verbatim), RingSettingsSeam (state type is the pure ui.ring
model), CallCoordinatorSeam (bounded: only the sheet's 3 syncSipAccounts ops
:411/:456/:828; full coordinator seam is a later incall slice),
RemoteControlKeySeam (single op listKeys().size, runCatching kept inside the
impl), SpamListsSeam (pure/primitive ops; flows carry field-identical mirrors
SeamSpamListRow/SeamPendingAdd/SeamSpamListError/SeamSpamListRefusal with same
enum entry names for valueOf mapping; beginAdd Boolean installed, confirmAddValid
Boolean forwarding the flow carrier's opaque `ref` so the store's instance-
identity stale-confirm no-op is preserved app-side; schedule() wraps
SpamListRefreshJob app-side; refusal mirrors DUPLICATE/FULL byte-same logic),
BackupSeam. Carriers: SeamRelayConfig, SeamPushRuntimeState, SeamPushDistributor,
SeamWebPushKeys, SeamBackupInspection, SeamRestoreSummary + SeamSpamRestoreResult,
SeamSpamListOffer/Row/PendingAdd/Error/Refusal + placement groupings.

BackupSeam return-type decision (one of the two audit options, documented):
pure mirror carriers inside kotlin.Result with identical field names —
**not** adapted to primitives/Strings (the screen's when-mappings and
restoredLines field reads stay byte-identical) and **not** moving the :data
RestoreSummary/SpamRestoreResult classes down (anti-resurrection name pinning
would force guard exemptions). Failures stay erased inside kotlin.Result so
the screen's existing `as? BackupException` casts keep working app-side;
restartServices wraps SettingsBackupManager.restartServices with the same
default, sipAccountsPresent/typedSpamListsPresent narrow the two instance reads.

LineStoreNotice starter handling: `SipForegroundService.start(app)` :21 used
the existing ForegroundServiceStarter seam (already a sheet param, passed down)
— `startSipForegroundService(context.applicationContext)` matches the previous
application-context start exactly; the ownership edge stays behind the existing
seam, no new narrow op swallowed it. Its `app: EvenStevenApp` param :15 retyped
to seams (storeClosed/storeLost Boolean flows derived app-side).

SpamListsSection UI retyped to the pure carriers where flows cross the seam
(rows/pendingAdd/errors/groupings); the app-side catalog/grouping internals stay
app-side screen imports (EvenStevenApp token only is banned), mappers
offerToSeam/seamToOffer/continentToSeam/countryToSeam/offerPlacementToSeam map
field-by-field. Screen carrier reads keep field names identical so rendering
code is byte-unchanged except types.

Guard: check 14 bans the EvenStevenApp token comment-stripped (slice-4 check-13
scan style) in migrated screens = app ui package, EXCEPT hosts
{MainActivity.kt, incall/InCallActivity.kt, CallIntentActivity.kt} matched by
path-exact suffixes (no basename matching, so same-named files elsewhere stay
scanned). Delta vs
the audit's host list: messages/MessagesTab.kt:392 keeps an out-of-scope
`org.evensteven.phone.EvenStevenApp.instance` app use (OUT OF SCOPE this slice),
so the exemption extends to `messages/MessagesTab.kt` as a documented
out-of-scope blocker — without it the clean-tree check would fail today.
Rebase prep onto rebased slice5 ship tip `8a127c230` (base merge `1d2113cef` chain)
brought main-side app-ui files with direct EvenStevenApp uses outside this
slice's settings-family cut: `EmergencyFallbackActivity.kt` keeps
`EvenStevenApp.instance.callCoordinator` as composition-root ownership (host
exempt path-exact beside the three) and `messages/MessagesConversation.kt`
keeps import :5 + applicationContext cast :320 as out-of-scope blockers
exempt beside MessagesTab — without both the clean-tree check fails
4 violations.
Ship rebase onto the slice5 ship head `8a127c230` (merged main `3fa619313`
chain) brought the counter-join #747 `messages/CounterJoinOfferDialog.kt`
(`rememberCounterJoinOffer(app: EvenStevenApp)` host param + import) outside
this slice's settings-family cut — exempted path-exact beside MessagesTab/
MessagesConversation so the clean-tree check passes again (2 violations
without it); the messages seam slice owns the rewiring.
SEAM_IFACES gains all 9 new iface names (anti-resurrection app-side);
SEAM_ALLOWED_IMPORTS needed no additions (seam files import only phone.model/
phone.ui prefixes already allowlisted); SEAM_PROJECTS unchanged (:data not
added). 10 new mutation cases in scripts/test_check_ui_module.py (resurrection
import/FQ/simple/remember/alias fail; comment mention clean; host exemptions
positive; MessagesTab blocker positive; seam-iface app-side resurrection fail).

Hosts: MainActivity/InCallActivity/CallIntentActivity/EmergencyFallbackActivity keep
EvenStevenApp.instance (exempt). androidTest SettingsBackupRestoreFlowTest hosts
SettingsBackupSection(backupSeam = AppSeamBackup) slice-4 precedent; test-side
app get() setup untouched. Source-pin markers kept verbatim
(onTurnOnBuiltInTailscale/builtInTailscaleEnabled/embeddedEnabled lines
unchanged; TailscaleCardOffGuardTest/SipAccountTurnOnGuardTest pins unaffected).

Validation: python3 scripts/check_ui_module.py --root . 0 violations;
scripts/test_check_ui_module.py full run 68 tests OK in 459.9s (58 pre-existing
+ 10 new check-14 cases; audit expected ~65-67, actual 68 delta reported);
build_ui_catalog --check errors=0 (two partial anchors repointed token-wise in
docs/remote-api/partials settings-main/notifications-onboarding-screening;
generated files uncommitted); check_dep_guard PASS; check_testtags 0 violations;
check_event_stream_gate clean; check_ui_screens 0 violations.

What stays blocked (next slices): MessagesTab.kt:392 EvenStevenApp app use
(out-of-scope, exempted in check 14); MessagesConversation.kt:320
applicationContext cast + :5 import (out-of-scope, exempted beside MessagesTab
rebase prep); CounterJoinOfferDialog.kt EvenStevenApp host param + import
(out-of-scope, exempted beside MessagesConversation ship rebase); MainActivity chrome EvenStevenApp sites;
InCallActivity glue; SipEngineSettingsState flow param; RegisterRemoteControlHost;
CarrierSmsHistoryHolder chrome; R-resource blockers.


