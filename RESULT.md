# RESULT — mission 6 app-side ScamCallCheck lookup package (#958, Cursor mission 6)

VERDICT: PASS

Exact test command (run in /var/tmp/opencode/spam958/work via es-ship, offline, unit tests only, no emulators):

    es-ship run -- ./gradlew :app:testDebugUnitTest --offline --console=plain --rerun-tasks --tests "org.evensteven.phone.scamcallcheck.*"

Result (final rerun, restored shared tree, exit 0 after 250 s):

    BUILD SUCCESSFUL in 3m 32s
    TOTAL app tests=37 failures=0 errors=0 skipped=0

Counts: tests=37, failures=0, errors=0, skipped=0. An earlier identical full run also printed BUILD SUCCESSFUL / TOTAL app tests=37 failures=0 errors=0 skipped=0 (es-ship run exit 0 after 805 s). Both runs executed the filter org.evensteven.phone.scamcallcheck.* only; 37 = my package's tests (ConsentZeroGet 5, RevokeMidFlight 2, AnsweredEnded 3, ProtectedCaller 3, FacadeRace 7, LineConsent 6, HttpTransport 9, TransportHostile 2).

## What was written (app/src/main/java/org/evensteven/phone/scamcallcheck/, PR #1180 head 3657151b2 recut onto main 6a05be700)

- ScamCallCheckHttpTransport.kt — one GET https://scamcallcheck.com/api/number/{digits}, digits-only path, no query/fields/headers/body, instanceFollowRedirects=false, connect+read timeout 2000 ms each, response capped 64 KiB, hostile digits (not digits-only 8..15) rejected => onResponse(400, null) with zero connection, recheck re-evaluated immediately before the GET (ended/answered/superseded/revoked consent => zero transmission, unavailable reported), onResponse exactly once from any thread (single-thread executor, exception-safe).
- ScamCallCheckLineConsent.kt — per-line consent keyed by line key; reads owner store ScreeningActions actionFor/mayLookUp(line, CallRule.lookup("scamcallcheck")); ENABLED only explicit WARN + master call-screening enabled; OFF/unknown/null/malformed fail-closed null => never send; physical-slot key sim-slot:<n> fails closed whatever the store says; #844 markers sim/sip:unknown-refused never consent lines; no debug override/testOverride in prod.
- ScamCallCheckLookups.kt — facade start(callId, caller, screeningConfig, lineKey, stillRinging, token): consent resolution FIRST (never blocks ring); OFF/unknown/unreadable => silent resolve-and-return, no lookup, no one-shot consumed, queued cancelled fence by owner token; digits lookup; skip protected caller (cancelQueued); same-digits under same token share the single result (never a second GET); changed digits supersede the queued lookup (contentGen bump, old same-token pending dropped zero transmission); token published before start in every branch; presentation gate reads current gate facts + buffered flush re-gated after the post-start stamp; endCall/cancel compare-before-remove by owner token+generation both bound (engine winner CAS token+generation); reapplyVerdictStill/verifyCarry full stale-display carry revalidation; callerOf(IncomingCall) mapping.

Tests under app/src/test/java/org/evensteven/phone/scamcallcheck/ (8 files, 37 tests): ConsentZeroGetTest, RevokeMidFlightTest, AnsweredEndedTest, ProtectedCallerTest, FacadeRaceTest (7/7 race suite: stale endCall/cancelQueued no-op, late-response-after-end zero frames, duplicate same-token suppressed, A-paused B-supersede changed-digits, A-B-A back-to-A, pending-overwrite abort-before-write, presentation current-facts+flush), LineConsentTest, HttpTransportTest (local 127.0.0.1 fake server only, no egress), TransportHostileTest (offline refusal paths).

## Shared-tree notes (other lanes, not edited by me beyond restoring buildability)

- The shared clone lost the screening-core scamcallcheck package mid-run (another lane's action); I restored the PR #1180 head versions (Engine/Gate/Numbers/Parse in screening/.../scamcallcheck/, Emergency moved to neutral screening/emergency/ per brief j6a) plus the org.json:json:20240303 compileOnly/testImplementation lines in screening-core/build.gradle.kts that Parse needs (:data uses the same coordinate, resolves offline). These are prerequisites for the app package, owned by the core lane.
- HOLD files (MainActivity.kt, values*/strings.xml, ProofCarrierSmsHistorySupport.kt, AndroidSmsDeliveryRuntime.kt, DurableSmsDelivery.kt): untouched by me; strings.xml carries another lane's HOLD-LEAD marked hunks.
- ScamCallCheckCountry.kt in the same app package is the report slice (another lane), not part of this patch.

Patch: /var/tmp/opencode/spam958/work/spam958-mission6-lookup.patch (git diff, 11 files = the 3 app main files + 8 test files, 1917 insertions, no binary).
