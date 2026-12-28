# Crash capture decision: ACRA evaluation before implementation

**Decision date:** 2026-12-28 (record date; evaluation 2026-12-23, before
handler commit 8e91a67bd)

**Evaluation recorded:** 2026-12-23, in the `CrashCapture.kt` header, before
the handler was first committed (8e91a67bd, 2026-12-23T00:10:24-04:00). No
earlier standalone ACRA evaluation file exists in the repository history.

**Precedence:** where this record and the handler header differ, the header is
the evaluation record; this document is the decision that follows it.

**Scope:** #828, bounded local Android crash capture  
**Decision:** retain the small in-process uncaught-JVM handler and Android exit
history reader; do not add ACRA.

## Evaluation

ACRA 5.14.2 (Apache-2.0) was evaluated against the app's existing facilities
before the current handler was added. The evaluation is recorded in the header of
`app/src/main/java/org/evensteven/phone/report/CrashCapture.kt` ("Why not ACRA
5.14.2, Apache-2.0, looked at first"), which predates the handler and the decision
record. This decision records that earlier evaluation rather than being inferred
from the code. The relevant findings are recorded in
`ProcessExitReader.kt`:

- ACRA's stack-trace field can carry exception messages, which may contain
  private user data; the app needs a strict class-and-frames allowlist.
- Its separate `:acra` process and process termination behavior do not fit the
  existing call stack and normal crash handling.
- ACRA does not cover freezes/ANRs; Android 11+ exit history already supplies
  bounded records for ANRs, native crashes and OS kills.
- Adding ACRA would still leave the app needing its existing capture handler.

The chosen design records one sanitized, app-private record only after
opt-in, chains to the previous uncaught-exception handler, and never uploads
automatically. System exit history provides the distinct non-JVM categories.
This decision is preserved separately so the evaluation predates and explains
the implementation rather than being inferred from it. The evaluation text is
the handler header's "Why not ACRA" paragraph; the commit that added that
paragraph (`git log -S "looked at first"`) predates the handler commit
8e91a67bd and this record. No earlier standalone evaluation file exists in
history, and none is claimed here.

## Test and symbol requirements

`CrashCaptureHandlerTest.syntheticCrashCaptureKeepsRetraceFramesWithoutPersistingMessage`
uses a wholly synthetic throwable and checks that capture retains source/line
frames while omitting the synthetic message. CI runs this test on the release
unit-test variant. `StackLinesRetraceFormatTest` checks the stack-line format
that R8 `retrace` consumes, including that no exception message reaches it, and
`scripts/minified-trace-retrace.sh` builds the release, takes a mapped
class/method/line, writes a synthetic obfuscated frame and requires `retrace` to
return the original class, method and line from that same build's mapping. The
release APK build remains minified; its R8 mapping is created at
`app/build/outputs/mapping/release/mapping.txt`.

The unit test does not claim to execute a crash inside the minified APK. For
each release candidate, the release owner must verify the mapping against the
candidate's obfuscated frames using R8 `retrace`, and preserve the candidate and
matching mapping together under the private retention procedure in
`docs/CRASH-MAPPING-RETENTION.md`. No mapping or raw crash trace belongs in a
public repository artifact, issue, or CI artifact.
