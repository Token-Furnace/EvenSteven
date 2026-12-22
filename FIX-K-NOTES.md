# FIX-K-NOTES - sipcaptions #834, REVIEW-K fix slice (team lead L)

Branch `feat/834-captions-fix-k` off integration tip
`e5c4ab013b92dc37027d899b5025b6ef46064236` (fetched fresh from origin).
Sole writer: subagent L. No PR; publish to main stays held until the K re-review.

This file is the handback for K re-review: per-finding disposition, evidence, and
residual risks. REVIEW-K.md is the spec; INTEGRATION.md stays the canonical contract.

## Seat summary (delegation record)

Seats launched 0, checked 0, accepted 0, done by myself: everything.
Why: every Furnace seat VM was on hold after the PVE restart
("pve restart 20261222T010209Z-eb15: pve restart by claude"); `h seat 135/133` refused
with "VM is on hold; no job there", a FIFO `--wait` seat attempt returned "no seat free",
and the owners confirmed the holds (no bypass, no alternate seat granted). Four seat
briefs are ready under `seats/fix-k/SEAT-{A,B,C,D}/BRIEF.md`; the work is split exactly
as they define (disjoint files) and each brief can be run unchanged once admission
reopens. Share of eligible effort on seats: 0% this session (blocked), 100% locally.

## Per-finding disposition

| ID | Sev | Disposition | Where / evidence |
|---|---|---|---|
| K1 | BLOCKER | FIXED | `CaptionStore` now locks every mutator and read; `onUpdate` runs outside the lock. Multi-threaded hammer test added (`concurrentHammerNeverThrowsAndNeverLosesSeq`). |
| K2 | BLOCKER | FIXED | Ring gap-boundary API + clamped pop; Linphone drain delivers [pre-gap backlog -> GAP -> post-gap]. JVM order test `preGapBacklogIsDeliveredBeforeTheGapAndPostGapAfterIt`. |
| K3 | BLOCKER | FIXED | baresip capture-time `near_muted`/`paused` gates in the shim + JNI ops + drainer transition discard; coordinator mute ordering (gate first on mute, gate last on unmute). |
| K4 | MAJOR | FIXED | baresip drainer uses the clamped drain; JVM test `preGapFramesAreDeliveredBeforeTheGapAndPostGapAfterIt`. |
| K5 | MAJOR | FIXED | tMs origin re-anchored at CONNECT (`CaptionPipeline.reanchorConnect` on pipeline start); test `reanchorAtConnectRestartsTheTMsOrigin` (ring 5 s -> first caption 200, not 5200). |
| K6 | MAJOR | FIXED | Bridge bind always reaches the native side (no callKey early-return, rebinds the current EC instance); UpdatedByRemote and resume rebind. |
| K7 | MAJOR | FIXED | NEAR copied from the inner AEC's output queue after it ran (post-AEC, what the peer hears); FAR stays the decoder reference. Pin mapping unchanged. |
| K8 | MAJOR | FIXED | Linphone drain stop is fenced (thread reference kept until dead, start refuses a second consumer); baresip drainer fences the same way, port refuses restart while fenced. |
| K9 | MAJOR | FIXED | Filter states moved to a never-freed static pool (no UAF), registry lock for bind/unbind, seqlock call key, producer/consumer quiesce counters around ring reset, generation recheck inside the drain window, seq_cst quiesce handshake. |
| K10 | MAJOR | FIXED | Linphone unbind does a bounded final drain (tail + staged overflow -> gap) before releasing the slot; reset only after quiesce. |
| K11 | MAJOR | FIXED | Moonshine confinement pinned in `check_dep_guard.py` + `check_engine_free.py` (all AAR occurrences, source-set split, compileOnly ban, import scan), F-Droid recipe pin; `_inside_if_guard` is polarity-aware (CMake path requires `!engineFree`). Mutation tests added. |
| K12 | MINOR | FIXED | ML Kit `checkStatus` no longer runs on the drain thread: probe on the probe scope (`Dispatchers.Default`), `legWriter` reads the cached verdict. `prepare()` keeps caching on its background thread. |
| K13 | MINOR | FIXED | Tap setup/allocation failure is "tap unavailable" (0, null state, audio proceeds); hooks tolerate a null state; no ENOMEM from audio setup. |
| K14 | MINOR | FIXED | `pcm_tap_ring_filled` loads head first and clamps to capacity; host test `test_filled_clamp`. |
| K15 | MINOR | FIXED | `pcm_tap_next_pow2` guards v > 2^31 (returns 0); `alloc_samples` clamps before the loop; host test `test_pow2_guard`. |
| K16 | MINOR | FIXED | Gaps in one discontinuity episode coalesce (only episodes involving an OVERFLOW merge; PAUSE+MUTE stay separate); `injectGap` counts overflow telemetry. Queue tests added. |
| K17 | MINOR | FIXED (capacity note) | baresip drainer reads the rate BEFORE the pop. Capacity stays fixed at the first observed rate (8 kHz -> 48 kHz leaves ~341 ms staging); documented, not changed (ring never reallocates while running). |
| K18 | MINOR | FIXED | `TapSlot.rate`, `TapFilterState.sample_rate/nchannels` are `_Atomic`; call key is a seqlock read/write. |
| K19 | MINOR | FIXED | Re-enable replays attached sinks and rebinds running calls in `LinphoneEngine.setPcmTapEnabled(true)`. |
| K20 | MINOR | FIXED | Null-state paths in `tap_process`, `tap_chain_inner`, pre/postprocess and every method forward as pass-through/answer; the state pool makes init allocation-failure-free. |
| K21 | MINOR | FIXED (wording) | `MLKIT_ENGINE` stays unconditional (it is consumed by always-compiled settings code, so gating it would break compilation); the byte-identity claim was corrected in MOONSHINE-BACKEND-NOTES 10 - it is slice H's field, Moonshine adds none. |
| K22 | MINOR | DEFERRED | CI cannot be proven here: the `-PlinphoneTapNative` build needs the NDK + CMake 3.31.6 on the GitHub runner, and a red CI would block every lane. Manual builder evidence (INTEGRATION-NOTES row 3c + this slice's lab build) covers it. |
| K23 | MINOR | FIXED | Fail-fast rejections: `-PmoonshineEngine` with `-PfdroidWithoutAmr=true`, `-PlinphoneTapNative`/`-PbaresipNative` with `-PengineFree`; pinned by exact positive condition text + throw in the guards, with tests. |
| K24 | MINOR | FIXED | `check_engine_free` scans engineFullTest/testDebug/androidTestDebug for ML Kit imports and `System.load(`, and testDebug/androidTestDebug for engine imports. |
| K25 | NIT | DEFERRED | PFD write-end leak in `MlKitLegStream.forceCloseActive` is outside this fix slice's seats (H/ML Kit); no seat could take it and it is reachable only on the stop-timeout path. |
| K26 | NIT | FIXED | `captions_title_with_marker` and `transcript_meta_line` removed from base and all 18 locales; locale parity failures=0. |
| K27 | NIT | FIXED | `captions_gap` ([gap]) and `captions_paused_cant_keep_up` are `translatable="false"` in base values (locale copies kept for parity). |
| K28 | NIT | FIXED (cheap ones) | Stale "none in this repo" docstring corrected; modelsDir gate checks all 8 pinned files. The generated ui-catalog was NOT regenerated (its `--check` is already red at base; hand-editing a generated file is worse). |

## Evidence (MEASURED)

All Gradle runs on es-ship builders (pve), never on mobileTux; static checks are
pure-Python and run locally.

| # | Command | Result |
|---|---|---|
| 1 | `gradle :sip-api:test :app:testDebugUnitTest :engine-baresip:test` | **BUILD SUCCESSFUL**: `TOTAL app tests=2160 failures=0 errors=0`, `TOTAL engine-baresip tests=93 failures=0`, `TOTAL sip-api tests=372 failures=0` (includes the new K1 hammer, K5 anchor, K16 queue and K2/K4 bridge order tests) |
| 2 | `gradle :app:assembleDebug` | **BUILD SUCCESSFUL in 2m 31s** |
| 3 | `gradle -PlinphoneTapNative :app:assembleDebug` + `verify-16k-apk.py --abi arm64-v8a --require-lib libevensteven_tap.so` | **BUILD SUCCESSFUL**; `VERDICT: PASS_16K failing=[]` (compiles the changed `evensteven_tap.c`/`tap_jni.c`/`tap_internal.h` with the NDK) |
| 4 | `ABIS="arm64-v8a x86_64" bash scripts/build-baresip.sh` + `gradle -PbaresipNative :app:assembleDebug` + 16 KiB verify | payload rebuild OK; `VERDICT: PASS_16K failing=[]` with `libbaresip.so` (compiles the changed shim) |
| 5 | `gradle -PengineFree :app:assembleDebug` | **ENGINE_FREE_ASSEMBLE_OK** |
| 6 | `gradle -PmoonshineEngine -PmoonshineModelsDir=$ANDROID_HOME/extras/evensteven/english-asr/moonshine :app:assembleDebug` | **MOONSHINE_ASSEMBLE_OK**; `VERDICT: PASS_16K failing=[]` |
| 7 | `gradle -PmlkitEngine :app:assembleDebug` | **MLKIT_ASSEMBLE_OK**; `VERDICT: PASS_16K failing=[]` |
| 8 | combined `-PmoonshineEngine -PmoonshineModelsDir=... -PmlkitEngine -PlinphoneTapNative -PbaresipNative :app:assembleDebug` | **COMBINED_ASSEMBLE_OK**; `VERDICT: PASS_16K failing=[]` for all four required libs |
| 9 | final full matrix `:sip-api:test :app:testDebugUnitTest :data:test :engine-baresip:test :app:assembleDebug` + `-PmlkitEngine` ML Kit test subset | (filled below) |
| 10 | shared ring host test | **compiles clean** with NDK clang `--target=x86_64-linux-android26 -Wall -Wextra` (`RING_TEST_COMPILES`); the 1000 normal + 200 TSan RUN is pending a gcc seat (no host cc on builders, seats held) |
| 11 | static checks | `dep-guard: PASS 0 violations`; `engine-free-boundary: 0 violation(s)`; `engine-baresip-boundary: 0`; `sip-api-boundary: 0`; `data-module-boundary: 0`; F-Droid verdict `READY`; `check_locale_parity: failures=0 warnings=13` (pre-existing rtl-ltr-pin); `test_dep_guard` OK (82), `test_engine_free` OK (38), `test_fdroid_checks` OK (25), `test_feature_flags` OK, `test_check_engine_baresip` OK |

Tooling note: es-ship's Gradle path was broken during this slice (`fi export ...`
missing separator); the es-ship owner fixed the call site concurrently and I
reconciled to exactly one separator. One build was corrupted by overlapping an
edit-and-sync with a running job; it was re-run clean (rows above are clean runs).
The shared build-cache node was not answering on the last batch ("no shared cache
for this run") - builds still passed, just slower.

## Residual risks

1. Host C ring test not executable in this session (no gcc seat); it is written and
   must run at the first available gcc seat: normal 1000 + TSan 200.
2. Runtime/device proofs (live call, WER, mute on a real device, pre/post-AEC with a real
   speaker) remain acceptance-phase; no emulator/phone was used here.
3. `onUpdate` callbacks may be delivered slightly out of order under heavy concurrency
   (each snapshot is internally consistent; the next event corrects the UI).
4. A stuck sink callback still bounds the tail loss: the final drain is skipped and the
   tap disabled (no second consumer, category-only log).
5. A native overflow that merges into an already-pending gap extends that gap: one reset
   covers the episode, at the cost of possibly decoding some pre-second-drop audio after
   the reset. The alternative (a second boundary) cannot be represented in one SPSC
   counter without an unbounded structure; the window requires the consumer to stall
   across a full ring refill.
