# #1475 superseded built-in refresh regression

- Added `UnifiedCallLogSupersededBuiltInRefreshTest.supersededRefreshAbandonsBuiltInLoopBeforePublication` in `app/src/test/java/org/evensteven/phone/data/UnifiedCallLogSupersededBuiltInRefreshTest.kt`.
- The source-pin verifies the batch-start generation guard occurs before `ctx.resolveAll(seq)`, a generation guard occurs inside the per-entry loop, and that guard precedes the Main publication gate. This is the intended negative control against stale publication.
- Validation: `es-ship run --on 350 -- ./gradlew --offline --console=plain :app:testDebugUnitTest`
- Result: `BUILD SUCCESSFUL in 5m 41s`; `TOTAL app tests=4554 failures=0 errors=0 skipped=1`.
- Policy/data-flow impact: test-only; no runtime behavior, permissions, data flows, SDKs, manifests, or store disclosures changed.
