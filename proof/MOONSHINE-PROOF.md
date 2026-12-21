# MOONSHINE PROOF - #834 sipcaptions, x86_64 emulator execution proof

Throwaway branch `proof/834-moonshine-emu` (worktree `proof-moonshine`, based on origin/main 1e47b8a1).
Nothing here merges directly; the ported backend lands later on the foundation branch.
Labels: **MEASURED** (this run), **VERIFIED** (source/doc), **PROPOSED** (design target), **GUESS**.

## 0. Executed? YES

A real x86_64 Android emulator ran `ai.moonshine:moonshine-voice:0.1.6` with the 8 staged Medium
Streaming EN model files and decoded streamed 16 kHz speech PCM: **6 of 6 instrumented tests passed**
(`OK (6 tests)`, final runs 3 and 4; `INSTRUMENTATION_CODE: -1` is the normal AndroidJUnitRunner
"success" code). Evidence: `proof-moonshine/proof/evidence/run3/`, `run4/` (instrument.txt,
logcat.txt, results.json) and `/tmp/opencode/moonshine-run-{3,4}.log`.

The two earlier runs failed on harness bugs, not on Moonshine: run 1 read the speech WAVs from the
wrong context (app instead of test APK), run 2 wrote them into the test package's own files dir,
which is not writable from the target process. Both were fixed and re-run; the model loaded and
decoded in every run.

## 1. Hardware / image (MEASURED)

- emulator-5592 on VM142 (`es142x2`), Android 16 / SDK 36, x86_64, 4 cores, 3 GB RAM.
- guest page size 4096 B (`getconf PAGE_SIZE`), so 16 KiB alignment is a repo rule here, not a
  runtime requirement of this image.
- qemu launched with `-accel on`, `/dev/kvm` present on the host: KVM accelerated.
- guest CPU flags include `sse4_2 avx f16c xsave popcnt aes` but **no `avx2`, no `fma`, no `bmi2`**.

## 2. What was built (this branch)

Instrumented test in `:app` (`app/src/androidTest/java/org/evensteven/phone/proof/MoonshineProofTest.kt`)
to reuse the app's signing/packaging instead of a new module. All build changes are gated by
`-PmoonshineProof`; with the property unset the tree behaves like main:

- `ai.moonshine:moonshine-voice:0.1.6` as implementation + androidTestImplementation.
- `shippedAbis` = x86_64 only (re-enables x86_64 packaging, mirroring the es-ship debug overlay);
  `packaging.jniLibs` keeps `lib/x86_64/**` (x86 still excluded).
- `-PmoonshineModelsDir=<moonshine model dir>` stages the 8 model files as root APK assets; the
  build fails fast when the dir has no `streaming_config.json`.

Builder APK (MEASURED): `app-debug.apk` 301,290,579 B before signing (257 MiB of model assets +
x86_64 natives), lab-signed f141597042a9bdd878d3df34e1f1882c6e5327ad8b52ed0dbdc03362b0282ab1,
sha256 7b3d38b9...; test APK 4.3 MB.

## 3. 16 KiB gate (MEASURED) - PASS

`> Task :app:verifyDebug16kNativeInputs` ran on the proof variant with `--abi x86_64` and passed:
`VERDICT: PASS_16K_INPUTS failing=[]` (70 graded libs). The Moonshine AAR x86_64 natives:
`libonnxruntime.so`, `libmoonshine.so`, `libmoonshine-jni.so` all `elf16k=True relro16k=True
max_pt_align=16384 [graded] OK`. DESIGN-B risk 6 is resolved for this artifact.
Full lines: `proof-moonshine/proof/evidence/16k-gate-x86_64.txt`.

## 4. Speech corpus (MEASURED provenance)

- piper `en_US-lessac-medium` (rhasspy/piper-voices, MIT) synthesized on a builder, resampled
  22050 -> 16000 Hz mono PCM16 with `scipy.signal.resample_poly`:
  - P1 "The weather in Vancouver is rainy again this afternoon." 2.694 s, RMS -14.86 dBFS
  - P2 "Please send the package to the front desk before noon." 2.705 s, RMS -16.25 dBFS
- real speech: moonshine-ai/moonshine test-assets `two_cities_16k.wav` (LibriVox, public domain),
  16 kHz, first 12 s, no verbatim reference ships with it -> reported, not graded.
- silence: 10 s of zeros at 16 kHz (the acceptance length is 60 s).

## 5. RTF (MEASURED, audio seconds / wall seconds)

| run | RTF whole stream | RTF analysis passes only |
|---|---|---|
| phrase 1 (2.69 s) | 1.19 / 1.23 | 0.99 / 1.02 |
| phrase 2 (2.71 s) | 1.43 / 1.45 | 1.10 / 1.07 |
| real speech 12 s | 1.24 / 1.26 | 1.17 / 1.23 |
| two streams (P1 / P2) | 0.72 / 1.17 (run 4), 0.82 / 1.35 (run 3) | - |

(pairs = run 4 / run 3). Silence is nearly free (RTF 74 / 52, the VAD skips it).
**Reading**: the emulator executes the model but is around real time (RTF ~1.2-1.45 end-to-end,
~1.0-1.1 per analysis pass) - a 4-vCPU KVM x86_64 emulator without AVX2. DESIGN-B's combined
RTF <= 0.7 target is PROPOSED for the S25 and is **not** met here; the DESIGN-B keep-up detector
would pause occasionally on this emulator. This is an execution proof, not an acceptance run.

## 6. Latency (MEASURED, run 4; run 3 similar)

| phrase | first correct partial | final event | engine lastTranscriptionLatencyMs |
|---|---|---|---|
| P1 | 1203 ms | 3296 ms | 1019 ms |
| P2 | 1001 ms | 2972 ms | 1064 ms |
| real 12 s | n/a (no reference) | 10485 ms | 640 ms |

"First correct partial" = first partial containing the reference's first two content words in
order (P1: weather, vancouver; P2: send, package). Partial timeline P1: 416 ms "The weather." ->
1203 ms "The weather in Vancouver is very cold" -> 2264 ms "... weekend." -> 3296 ms correct.
Model load: 2947 / 3572 / 6756 ms across runs. `setUpdateInterval(0.2)` was set and recorded;
the library treats it as a floor that stretches with pass cost (Transcriber.java:479-496).

## 7. Transcripts, actual vs reference (MEASURED, verbatim)

- P1 reference: `The weather in Vancouver is rainy again this afternoon.`
  actual final: `The weather in Vancouver is rainy again this afternoon.` (WER 0.000, both runs)
- P2 reference: `Please send the package to the front desk before noon.`
  actual final: `Please send the package to the front desk before noon.` (WER 0.000, both runs)
- real speech 12 s actual final (run 4):
  `It was the best of times, it was the worst of times. It was the age of wisdom, It was the age of foolishness. It was the epoch of belief. It was the epoch of engagement.`
  (run 3 ended `... the epoch of England.`; the true text is "...epoch of incredulity". The tail
  segment at the 12 s cut is unreliable - reported, not graded.)

## 8. Silence (MEASURED)

10 s of zeros, raw decoder: **0 text events** (no partial, no final). With the DESIGN-B §7 energy
gate applied in the harness: **0 of 125 chunks fed**. Both behaviors recorded; no hallucinated text
on silence in this run.

## 9. Two-stream check (MEASURED) - no contamination

Two streams on ONE Transcriber, fed different phrases from two threads concurrently:
- stream 1 text: `The weather. The weather. The weather in Vancouver ... is rainy again this afternoon.`
- stream 2 text: `Please do. Please do. Please send the package to ... the front desk before noon.`
- cross-contamination stream1 false, stream2 false; both feeder threads finished; no crash.
DESIGN-B risk 2 (thread safety of two streams on one native transcriber) is **supported by this run**
(one emulator run, not a stress test).

## 10. Seats and delegation

Seat jobs: 5 launched, 3 results accepted (usable), 1 infrastructure death, 1 relaunch accepted.
Checks: 3 started; 2 returned UNSURE because the result artifact was not visible inside the check
sandbox (a retrieval gap, not a content disagreement), 1 (flint, checking seat A's scripts by
re-running them) was still running at report time. Every job is graded with `h score`.
Briefs and materials: `proof-moonshine/seats/`.
Done by myself: worktree and harness code, Gradle gating, TTS generation on the builder, all
builds/signing, emulator claim and runs, evidence collection, this report.

## 11. Caveats / open

- One emulator (5592), one image (SDK 36 x86_64), 2 final runs; RTF varies ~±10% run to run.
- The app APK was installed with `adb install -r -d` (versionCode 12 over the current 124) on the
  claimed emulator; signer matched the lab signer, nothing was uninstalled.
- 60 s silence and the third repetition in DESIGN-B §8 are not run; 10 s silence was.
- The x86_64 APK is a lab-only artifact (257 MiB bundled model) - not for distribution.

## 12. Reproduce

- `es-ship run -- gradle --console=plain :app:assembleDebug :app:assembleDebugAndroidTest -PmoonshineProof -PmoonshineModelsDir=<sdk>/extras/evensteven/english-asr/moonshine`
- claim an x86_64 emulator on the board, then `proof/run-on-emu.sh` / `proof/run-on-emu2.sh` on the emulator host
  (install lab-signed APKs, airplane-mode on, `am instrument -e class org.evensteven.phone.proof.MoonshineProofTest`).
