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
- `:ui` -> `:core-model` (`api`, ui/build.gradle.kts) — the only project
  dependency; no AndroidX/Compose beyond the library defaults, no engines.

Nothing in `:ui` depends back on `:app` or any feature module. The boundary is
enforced lexically by `scripts/check_ui_module.py` (source purity: no app-only
package imports — `org.evensteven.phone.{diagnostics,service,remote,ring,sms,
i18n}`, no `org.evensteven.phone.R`/`EvenStevenApp`/`BuildConfig`, no
`org.evensteven.*` import outside `{phone.model, phone.ui}`, no SIP-SDK/engine
import or fully-qualified reference, indented imports included; resource-free
module; manifest declares no permissions/components; build shape: literal
`project(":core-model")` only, no dynamic `project()`/`apply(from:)`, no engine
artifact; wiring: settings include + app dependency; anti-resurrection of moved
declarations in app's ui package java and kotlin roots, nested included; presence
of every moved declaration in `:ui`), with 19 mutation-tested cases in
`scripts/test_check_ui_module.py` (run in CI next to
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
| `ui/components/LinePickerDialog.kt` | `R.string.*` shared with app-side dialpad/settings files (e.g. `sip_uri_needs_sip_line` used by `ui/dialpad/DialpadLineSelector.kt`, `section_sim_cards` by `ui/settings/SettingsLinesSections.kt`); `import org.evensteven.phone.R:41`; `import org.evensteven.phone.diagnostics.EvenStevenEvents:42` (call `:283`); ~~`labelRes` app-side extension `RegistrationState.labelRes` (`app/src/main/java/org/evensteven/phone/model/SipAccount.kt:40`) used at `:224`~~ RESOLVED slice 2 (de-resourced `RegistrationState.labelKey` in :core-model, app resolver `registrationStateLabelRes`, same strings/locales; commit listed below); `internal fun isolateLtr` (`ui/BidiText.kt:23`) imported `:50` |
| `ui/contacts/ContactCardSheet.kt` | `import org.evensteven.phone.R:72`; `EvenStevenEvents.text` calls `:264,:274`; ~~`RegistrationState.labelRes` app extension at `:352`~~ RESOLVED slice 2 (same de-resource as LinePickerDialog row); `ui.CallHistoryIndicator` (app-side, `R`-bound) `:74`; platform imports `:3-11`, inline effects `:194-204`, `:260` |
| `ui/settings/LinesAndSettingsSheet.kt` + settings sections | `val app = remember { EvenStevenApp.instance }` `:182` with ~20 direct `app.*` calls (`:184,:186-187,:338,:371,:375,:379,:381,:387,:395,:423,:425-426,:429,:587-612,:697,:700`); `SipForegroundService.start(context)` `:377`; `RegisterRemoteControlHost(...)` `:242` (#489 app-side composable); app-only packages `ring.*` (`AccountRingSettings` `:79` etc.), `service.*` (`:82-85`), `remote.*` (`:55`), `sms.*` (`:88`), `diagnostics` `:87`; settings sections import `ring`/`service`/`network` app types (`SettingsLinesSections.kt:63-65,69`, `SettingsRingDialogs.kt:36-38`, `SettingsSectionLogic.kt:21-22`) |
| `ui/MainActivity.kt` `EvenStevenMainScreen` chrome | app-repository collection `:258-279` via `EvenStevenApp.instance` (`:191,260`), 11 repositories (`settingsRepository` x32, `callCoordinator` x29, ...), `RegisterRemoteControlHost` `:440`, `SipForegroundService.start` `:586`, permission launchers `:476-532` (activity ownership stays app-side by acceptance) |

Follow-up slices (in dependency order): ~~de-resource the shared `labelRes` extensions or move them with their enums~~ DONE slice 2 (commit listed below; every shared-enum labelRes/nameRes extension de-resourced to a home-module `labelKey` + app resolver; app-owned enums and local composable when-mappings stay); extract `ring`/`service`/`remote`/
`sms` app-only packages (or seam them behind provider interfaces) before the
settings sheet can move; move `EvenStevenEvents` emission behind a sink seam;
then move screens byte-identically into `:ui`.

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

## User data / upgrade path

No resource, `applicationId`, signing, storage-key, schema or preference change
is part of this slice: the moves are source-level only inside `:app`'s ui
package into `:ui`; `:app` keeps `namespace = org.evensteven.phone` and the
same `applicationId`, and nothing reads or writes user data differently.
Existing user data and the one-app upgrade path are preserved.
