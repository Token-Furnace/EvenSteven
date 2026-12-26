# Remote-control API catalog (#489 slice A)

Everything you can see and do in the EvenSteven UI, as data, for the
authenticated JSON remote-control API. **Availability: debug/lab builds
only.** Release artifacts (Play, F-Droid, direct download, smsRoleProof
release) contain no remote-control server, session manager, key store,
switch or banner; see [../REMOTE-CONTROL.md](../REMOTE-CONTROL.md) for
build/pair/verify instructions. (arch-core B2 envelope v2 as
amended by the 2026-12-18 signing decision: length-prefixed framing,
guard canonical Ed25519 signing — see kat-vectors.json in
feature-remotecontrol test resources — requestId idempotency, emergency numbers
hard-blocked, no redaction over an authenticated session).

| file | what |
|---|---|
| `ui-catalog.json` | generated, not committed (see below): one per screen/tab/dialog/sheet/menu/notification/control/field/state. Each has the proposed testTag `id`, parent, role, label (with string resource), states, actions, code path + source anchor, data source + source anchor, and baresip/Linphone parity. |
| `ui-catalog.md` | generated human-readable index of the same catalog, not committed. Do not edit by hand. |
| `partials/*.json` | per-area source partials the catalog is merged from (dialer/shell, history, contacts, messages, settings, accounts+network, in-call, notifications/onboarding/screening). |
| `telemetry-needs.md` | every read our lanes/tests currently make (166 patterns, 515 files mined), mapped to the `seen` field/query that replaces it; 61 gaps become explicit `seen.telemetry.*` fields. |
| `telemetry-patterns.json` | machine-readable companion of telemetry-needs (pattern, evidence, source files). |
| `api-schema.json` | JSON Schema (draft 2020-12) for the `seen` tree, `action` requests, wire envelope, and this catalog. |
| `device-check.md` | S20 + S25 uiautomator comparison against the catalog (redacted). |

`ui-catalog.json` and `ui-catalog.md` are build outputs of `partials/*.json`
and are gitignored. Generate them before reading them (CI does this first).
A branch that still changes them resolves the merge conflict with
`git rm --cached docs/remote-api/ui-catalog.json docs/remote-api/ui-catalog.md`.

Generate and verify:

```
python3 scripts/build_ui_catalog.py --root .          # merge partials -> json+md, coverage check
python3 scripts/build_ui_catalog.py --root . --check  # validate only
python3 scripts/check_testtags.py --root .            # testTag guard (baseline shrinks as tags land)
```

### Source anchors

Partials never cite line numbers. A reference is ``path#`anchor```:

| Anchor | Means |
|---|---|
| ``#`function\|kind:name\|signature``` | one interactive site: the `check_testtags.py` fingerprint |
| `` ...~tag=<testTag>`` or `` ...~N`` | suffix when one file has several sites with that fingerprint |
| ``#`name``` | a declaration, for code that is not a control; never counts as coverage |
| ``File.xml#`name``` | the element with that `name` / `android:name` |

To get the anchor for a new control, run the check: its error prints the
string to paste into `codeRef` (or `codeRefAlso`). Changing a control's
handler changes its anchor; moving code does not.

A branch opened before anchors will conflict in the partials. Merge `main`,
resolve the code conflicts, leave the partials conflicted, then:

```
git rm --cached --ignore-unmatch docs/remote-api/ui-catalog.json docs/remote-api/ui-catalog.md
python3 scripts/build_ui_catalog.py --convert
git add docs/remote-api/partials
```

It merges each partial entry by entry (line numbers never count as a change)
and turns remaining `path:line` refs into anchors. Review the lines it prints
(`both sides changed`, `deleted on one side`, `attached by proximity`,
`stale ref`): they name everything that was dropped. Paste the
anchors named by any `uncovered interactive site` error.

Coverage is script-verified: 100% of interactive sites
(every `check_testtags.py` site plus every other `onClick =` in `app/src/main`,
each by its own anchor) and
100% of `R.string.*` referenced from app Kotlin are accounted for by a
catalog entry. Each area was checked by an independent checker seat
(all AGREE; concrete fixes applied and re-validated).

## Live event feed: `events.poll` (#834)

The app's existing in-memory event stream (`EvenStevenEvent`, one canonical
one-line JSON record per observed fact) is served over the same signed
request/response API:

```
events.poll  payload {"after": <cursor>, "max": <1..256>, "waitMs": <0..10000>}
             result  {"v":1,"first":F,"next":N,"lost":L,"events":[...]}
```

`after` is the previous page's `next` (0 starts at the oldest retained event).
With `waitMs > 0` the request long-polls until a newer event exists or the
budget expires - the live-push shape of this request/response protocol (the
frame codec has no streaming responses). `lost` counts events evicted from the
bounded ring since the caller's cursor, so a slow client knows it missed some.
Each poll is a new request with a fresh `requestId`: a retried requestId
replays the cached response instead of waiting again.

Caption events have `type:"caption"` with `call`, `side` (near/far), `kind`
(partial/final/gap/speech_no_text/engine_stalled), `utterance_id`, `text`
(partial/final), `start_ms`/`end_ms` (call-relative), `engine`, and for health
events `rms_dbfs`, `dropped_ms`, `gap_count`, `rtf` (the backend's
call-to-date real-time factor when it measures one; null for engines without
RTF, and always null on text events), `reason`.

Gating matrix (documented in `EvenStevenEvents.kt`):

| condition | caption events |
|---|---|
| captions OFF for the call | none of any kind (store + pipeline gates) |
| captions ON, event master switch OFF | none (dispatcher drops at emission) |
| captions ON, master switch ON, no API client | in-memory ring + metadata-only logcat line (caption text dropped) |
| captions ON, master switch ON, authenticated `events.poll` | full text in the signed response |
| authenticated session ends | master switch auto-offs (#507 pattern); nothing new is served |

Caption text reaches only an authenticated remote-control client the user
enabled. The logcat form is redacted with `EvenStevenEventSanitizer`; the ring
keeps the event verbatim and is never written to disk.


Follow-ons (separate PRs, ids already decided here):

1. Apply the catalog `id`s as Compose `testTag`s area by area; delete
   the corresponding `scripts/testtag_allowlist.txt` baseline entries
   (187 interactive sites at `fb3000b7`) as each area lands.
2. Slice B/C/D/E implementation against `api-schema.json`
   (loopback + tsnet transports, `seen.get`, `action.*`).
3. Device dumps of in-call/incoming screens via the lab PBX (no calls
   were placed on the daily-driver handsets for this catalog).
