# Private crash mapping retention and retrace

R8 mappings are deobfuscation material and must not be published. A release
candidate owner is responsible for keeping the mapping produced by the exact
minified candidate together with that candidate's immutable build identifier.
The mapping is generated at:

```text
app/build/outputs/mapping/release/mapping.txt
```

## Release procedure

## Release procedure

1. Run `./scripts/minified-trace-retrace.sh`, which builds the release candidate
   from its exact commit with `:app:assembleRelease` (the release build has R8
   minification enabled) and re-runs the retrace check on that build's own
   mapping before the build workspace is cleaned.
2. Before cleaning the build workspace, verify the mapping exists and use that
   exact file with the R8 `retrace` tool against the candidate's synthetic
   obfuscated crash frame. Confirm the result resolves to the expected source
   class and line. Do not use a mapping from another commit or variant.
3. Store the mapping outside the repository in the release team's restricted,
   encrypted private retention store. Record only the commit/build identifier,
   mapping digest, retrace pass/fail, access owner, and retention expiry in the
   release record. Do not copy mapping contents or crash traces into public CI
   logs, GitHub artifacts, issues, or pull requests.
4. Limit access to the release owner and designated crash-response maintainers.
   Keep it only for the applicable seven-day release-evidence window unless an
   explicitly authorized incident hold requires longer retention; then securely
   delete it and record the deletion. Never retain real user crash records as
   part of this synthetic test.

The automated check `scripts/minified-trace-retrace.sh` (also wired into this
retrace procedure above) is the gate a release candidate must pass: it rebuilds
the release from that exact commit and re-runs the same retrace on the new
mapping. The lane's acceptance harness checks that wiring, retention and the
decision record; it is a lab-only tool, is not part of the app build, and is not
committed here.

The synthetic release-unit test
`CrashCaptureHandlerTest.syntheticCrashCaptureKeepsRetraceFramesWithoutPersistingMessage`
checks the bounded local capture shape, source/line frame retention, and
exclusion of a synthetic exception message. `StackLinesRetraceFormatTest` checks
that the lines carry the exact `retrace` frame form, source class, file and line,
and that no exception message enters them. A release-variant unit test does not
execute minified app bytecode.

`scripts/minified-trace-retrace.sh` automates the per-candidate minified retrace
for a build: it builds that commit's release, takes a class/method/line from the
resulting mapping, writes a synthetic obfuscated frame and runs R8 `retrace` on
the same mapping, requiring the original class, method and line back. The
mapping and the frame therefore come from the same build, and neither is
uploaded. A mapping from another commit or variant must still not be substituted;
this document does not claim that an emulator crash was exercised.
