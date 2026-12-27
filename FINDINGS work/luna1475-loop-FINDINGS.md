Issue #1475 repository-loop slice

- Changed `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt` only; committed as `032e8cbd8` on `fix/1475-recents-builtin-perf`.
- Built-in name lookup input is deduplicated by `(lineId, remoteNumber)`. A null-line fallback is attempted once per pair only when the line-specific lookup misses; a null-line entry is never looked up twice.
- Generation is checked at the batch start and before each distinct lookup. A superseded refresh exits its `refreshMutex` block before publication; existing publication checks are unchanged.
- Item 4 (publish rows first, names afterward) was skipped: safely separating resolution from publication depends on preserving the full `HistoryPublication.visible` resolver behavior, and this bounded change does not establish that equivalence.
- Requested CT350 test was attempted: `es-ship run --on 350 -- ./gradlew --offline --console=plain :app:testDebugUnitTest --tests '*UnifiedCallLog*' :data:test`. It failed before Gradle ran: `es-ship run: sending failed ... FileNotFoundError: ... sent.next -> sent.json` (exit 1 after 5s). No test result is claimed.
- The requested counting/generation-abandon regression test was not added: this repository slice only provides the repository file, and the platform-name seam lives in the concurrently owned `BuiltInNumberNames.kt`. The implementation is not yet verified red-then-green; add/execute that regression test with the owner of that seam.
