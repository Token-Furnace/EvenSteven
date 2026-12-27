# #1475 counting-fake acceptance findings

- Added `BuiltInNumberNamesCountingTest.snapshot batches platform list and repeated history numbers`.
- The 328-row history contains 20 distinct numbers, each repeated 16/17 times. Per batch observed: `emergencyNumbersOrNull` 1 read; subscription snapshot supplier 1 read; `isEmergencyNumber` 20 queries for 20 distinct values. A second snapshot repeated the same exact 1/1/20 counts for that batch (40 platform queries total across both).
- Subscription count is exercised through the class's internal snapshot-supplier seam, rather than a real `SubscriptionManager` getter; framework services are unavailable in plain JVM tests. Production's default still reads `activeSubscriptionInfoList` through the original path.
- CT350 requested command passed: `es-ship run --on 350 -- ./gradlew --offline --console=plain :app:testDebugUnitTest :data:test` — BUILD SUCCESSFUL; 4,553 app tests, 0 failures, 0 errors, 1 skipped; `:data:test` up-to-date.
- Supersede/abandon loop behavior is not tested by this counting test. Existing `UnifiedCallLogRepository` contact-name cursor loop at lines 916-918 yields each cursor row, but no cancellation/supersede-specific test for that loop was found in the relevant call-log tests. No loop production changes made.
- No policy/data-flow changes: unit test and constructor seams only; no permissions, SDKs, store copy, or delivery changes.
