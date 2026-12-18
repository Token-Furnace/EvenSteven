# Changelog

All notable changes to EvenSteven are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).
Releases happen only at milestones; see [docs/RELEASING.md](docs/RELEASING.md).
Earlier lab builds (versionCode 9 to 12, never tagged) are described in
`fastlane/metadata/android/en-US/changelogs/`.

## [Unreleased]

Work merged since the lab build `1.1.9-dev` (versionCode 12), heading for
v1.2.0 "Daily driver". Grouped by area; a few PRs are linked per theme.

### Network: SOCKS5, TURN and built-in Tailscale

- SIP signaling routes are described once and shared by both engines, and
  fail closed instead of silently switching routes
  ([#146](https://github.com/WikiSteve/EvenSteven/pull/146),
  [#337](https://github.com/WikiSteve/EvenSteven/pull/337)).
- SIP over TLS through an authenticated SOCKS5 proxy: wire codec, handshake
  state machine, TLS dialer and account settings
  ([#224](https://github.com/WikiSteve/EvenSteven/pull/224),
  [#263](https://github.com/WikiSteve/EvenSteven/pull/263),
  [#346](https://github.com/WikiSteve/EvenSteven/pull/346)).
- Relay-only TURN media policy with a grace period before a call is ended
  for lack of a relay ([#165](https://github.com/WikiSteve/EvenSteven/pull/165),
  [#282](https://github.com/WikiSteve/EvenSteven/pull/282)).
- Built-in Tailscale: TLS ends at the SIP relay bridge so audio flows both
  ways, relay routing is offered when the built-in node is on, guided
  sign-in when the node needs a login, and relay diagnostics in logcat
  ([#381](https://github.com/WikiSteve/EvenSteven/pull/381),
  [#424](https://github.com/WikiSteve/EvenSteven/pull/424),
  [#433](https://github.com/WikiSteve/EvenSteven/pull/433),
  [#456](https://github.com/WikiSteve/EvenSteven/pull/456)).

### Messaging: carrier SMS and MMS

- Carrier SMS and MMS in the separate `smsRoleProof` build: role
  eligibility, inbound multipart handling with independent sender alerts,
  outgoing SMS bound to an explicit SIM with per-part tracking, and an
  activation slice ([#147](https://github.com/WikiSteve/EvenSteven/pull/147),
  [#160](https://github.com/WikiSteve/EvenSteven/pull/160),
  [#326](https://github.com/WikiSteve/EvenSteven/pull/326),
  [#460](https://github.com/WikiSteve/EvenSteven/pull/460),
  [#466](https://github.com/WikiSteve/EvenSteven/pull/466)).
- MMS message model, outgoing state machine and inbound descriptor,
  participant and transfer handling; MMS is receive-only for now
  ([#171](https://github.com/WikiSteve/EvenSteven/pull/171),
  [#196](https://github.com/WikiSteve/EvenSteven/pull/196),
  [#327](https://github.com/WikiSteve/EvenSteven/pull/327)).
- The standard build stays free of SMS permissions and components
  ([#218](https://github.com/WikiSteve/EvenSteven/pull/218),
  [#269](https://github.com/WikiSteve/EvenSteven/pull/269)).

### VoIP: SIP calls

- Incoming SIP calls bind to the exact local account, refuse ambiguous or
  stale connections and log every decline path
  ([#142](https://github.com/WikiSteve/EvenSteven/pull/142),
  [#316](https://github.com/WikiSteve/EvenSteven/pull/316),
  [#397](https://github.com/WikiSteve/EvenSteven/pull/397)).
- Mandatory media encryption is enforced for the whole call
  ([#144](https://github.com/WikiSteve/EvenSteven/pull/144),
  [#321](https://github.com/WikiSteve/EvenSteven/pull/321)).
- Hold and resume are confirmed before the controls change; DTMF is
  validated and refused audibly on held calls
  ([#181](https://github.com/WikiSteve/EvenSteven/pull/181),
  [#320](https://github.com/WikiSteve/EvenSteven/pull/320),
  [#314](https://github.com/WikiSteve/EvenSteven/pull/314)).
- Three-way conference with explicit participant controls and opt-in,
  consent-based local recording
  ([#268](https://github.com/WikiSteve/EvenSteven/pull/268),
  [#323](https://github.com/WikiSteve/EvenSteven/pull/323),
  [#325](https://github.com/WikiSteve/EvenSteven/pull/325)).
- Second SIP engine: pinned libbaresip build with a JNI shim; the app keeps
  using Linphone and never falls back between engines silently
  ([#216](https://github.com/WikiSteve/EvenSteven/pull/216),
  [#419](https://github.com/WikiSteve/EvenSteven/pull/419)).

### Media: audio routes

- Bluetooth playback and microphone routes are reported as they really
  are, and stale route confirmations no longer leak between calls or
  devices ([#139](https://github.com/WikiSteve/EvenSteven/pull/139),
  [#310](https://github.com/WikiSteve/EvenSteven/pull/310),
  [#426](https://github.com/WikiSteve/EvenSteven/pull/426)).

### Cellular: SIM calls, caller ID and screening

- SIM line picker shows only real SIM accounts and rechecks the selected
  SIM before dialling ([#145](https://github.com/WikiSteve/EvenSteven/pull/145),
  [#334](https://github.com/WikiSteve/EvenSteven/pull/334)).
- Caller name and number presentation is respected everywhere; live
  caller identity refreshes when contacts change
  ([#141](https://github.com/WikiSteve/EvenSteven/pull/141),
  [#271](https://github.com/WikiSteve/EvenSteven/pull/271),
  [#335](https://github.com/WikiSteve/EvenSteven/pull/335)).
- Blocked, declined and missed calls stay distinct in both history views
  ([#89](https://github.com/WikiSteve/EvenSteven/pull/89),
  [#292](https://github.com/WikiSteve/EvenSteven/pull/292)).
- Optional call-screening role with local allow and block rules; every
  blocked call is silent and logged
  ([#174](https://github.com/WikiSteve/EvenSteven/pull/174),
  [#324](https://github.com/WikiSteve/EvenSteven/pull/324),
  [#425](https://github.com/WikiSteve/EvenSteven/pull/425)).
- Caller-name source badges and personal caller labels in Recents and
  during calls ([#204](https://github.com/WikiSteve/EvenSteven/pull/204),
  [#307](https://github.com/WikiSteve/EvenSteven/pull/307)).
- In-call controls follow the right call: ACTIVE-only keypad, hold and
  merge tiles, honest mute and hold state
  ([#467](https://github.com/WikiSteve/EvenSteven/pull/467)).

### Experience: accessibility and languages

- TalkBack labels for call controls, settings and messages; compact
  layouts for narrow screens and large text
  ([#342](https://github.com/WikiSteve/EvenSteven/pull/342),
  [#358](https://github.com/WikiSteve/EvenSteven/pull/358),
  [#407](https://github.com/WikiSteve/EvenSteven/pull/407)).
- CLDR plurals and right-to-left isolation across all 19 locales; tabs,
  filters and search survive screen rotation
  ([#312](https://github.com/WikiSteve/EvenSteven/pull/312),
  [#340](https://github.com/WikiSteve/EvenSteven/pull/340),
  [#423](https://github.com/WikiSteve/EvenSteven/pull/423)).
- Incoming calls stay answerable when full-screen access is unavailable
  ([#127](https://github.com/WikiSteve/EvenSteven/pull/127),
  [#336](https://github.com/WikiSteve/EvenSteven/pull/336)).

### Privacy

- Data-flow inventory and a final privacy notice, linked from Settings
  ([#123](https://github.com/WikiSteve/EvenSteven/pull/123),
  [#229](https://github.com/WikiSteve/EvenSteven/pull/229),
  [#468](https://github.com/WikiSteve/EvenSteven/pull/468)).
- Private call and account details removed from diagnostics
  ([#99](https://github.com/WikiSteve/EvenSteven/pull/99),
  [#103](https://github.com/WikiSteve/EvenSteven/pull/103)).
- Foreground service types documented per call state, with no silent
  type switching ([#270](https://github.com/WikiSteve/EvenSteven/pull/270),
  [#329](https://github.com/WikiSteve/EvenSteven/pull/329)).

### Architecture

- Pure modules split out of the app: `:core-model`, `:core-routing`,
  `:core-messaging`, `:data`, `:sip-api`, `:telecom-sim`, `:feature-push`
  and `:engine-baresip` ([#163](https://github.com/WikiSteve/EvenSteven/pull/163),
  [#258](https://github.com/WikiSteve/EvenSteven/pull/258),
  [#378](https://github.com/WikiSteve/EvenSteven/pull/378),
  [#418](https://github.com/WikiSteve/EvenSteven/pull/418)).
- Feature manager for optional features with runtime capability flags
  ([#137](https://github.com/WikiSteve/EvenSteven/pull/137),
  [#275](https://github.com/WikiSteve/EvenSteven/pull/275)).

### Distribution and CI

- Release checks in CI: 16 KB alignment of the release APK and of the
  bundle splits, release-evidence manifest, Play permission guard and a
  no-AMR F-Droid smoke build ([#71](https://github.com/WikiSteve/EvenSteven/pull/71),
  [#120](https://github.com/WikiSteve/EvenSteven/pull/120),
  [#124](https://github.com/WikiSteve/EvenSteven/pull/124),
  [#319](https://github.com/WikiSteve/EvenSteven/pull/319)).
- Boundary checkers for dependencies, routing, locales, accessibility and
  foreground services ([#125](https://github.com/WikiSteve/EvenSteven/pull/125),
  [#195](https://github.com/WikiSteve/EvenSteven/pull/195),
  [#205](https://github.com/WikiSteve/EvenSteven/pull/205)).
- F-Droid recipe pinned to an immutable commit with a rehearsal checklist
  ([#311](https://github.com/WikiSteve/EvenSteven/pull/311)).
- Release process, milestones and draft-release workflow
  ([#485](https://github.com/WikiSteve/EvenSteven/issues/485)).

[Unreleased]: https://github.com/WikiSteve/EvenSteven/commits/main
