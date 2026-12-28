# Speech-to-text engines on the two test phones

State: 2026-12-23. Issue: [#834](https://github.com/Token-Furnace/EvenSteven/issues/834).
Only free engines that run on the phone are considered.

- **Tested**: ran on that phone. The numbers next to it are measured there.
- **Not tested**: nobody has run it on that phone. An installed package is not a test.
- **No route**: a stated reason why it cannot run, or why we found no ready way to run it.

## Phones

| | S25 Ultra | S20 FE 5G |
|---|---|---|
| Model, chip | SM-S938W, Snapdragon 8 Elite (SM8750) | SM-G781W, Snapdragon 865 (SM8250) |
| Android API level | 37 | 33 |
| Google AICore (needed for ML Kit Advanced) | installed, 26.11.12.4 | not installed |
| Speech Services by Google | installed, 20261123.02 | installed, 20261123.02 |
| Live Transcribe | 9.1.1 | 6.6 |
| Samsung offline language model package | 3.0.00.37 | not installed |
| Speech services open to apps | Google (default), Android System Intelligence, a Facebook app | the same three |

Read from the phones over adb on 2026-12-23.

## The table

| Engine | Runs on | S25 Ultra | S20 FE 5G |
|---|---|---|---|
| Moonshine Medium Streaming | CPU | **Tested** (benchmark): see "S25 Ultra benchmark". Earlier, one call: 15 final lines from the far side, no gaps. | **Tested, partly.** Text in both directions, in separate calls. Silence gave no text. First decode 5.7 s after start; the start of the call was lost. App memory 911 MB. One CPU reading: 96.5 % of one core. Accuracy, delay and speed not measured. |
| Moonshine | GPU, NPU | Not tested. No ready build found. | Not tested. No ready build found. |
| ML Kit Basic | not documented by Google | Not measured. `checkStatus()` = 1 (downloadable): the model is not on the phone. | Not tested. Meets the API 31 minimum. |
| ML Kit Advanced (Gemini Nano) | not documented by Google | Not measured. `checkStatus()` = 1 (downloadable): the model is not on the phone. | **Failed**: `BINDING_FAILURE`, AICore is not on the phone. The chip is not on Google's list. |
| Android `SpeechRecognizer`, Google service | not known | Not tested | Not tested |
| Android `SpeechRecognizer`, Android System Intelligence | not known | Not measured. On-device recogniser: error 13 (language unavailable), the en-US pack is not on the phone. | Not tested |
| Live Transcribe app | not known | Not tested. No public interface found for feeding it call audio. | Not tested. Same. |
| Samsung Transcript Assist (Galaxy AI) | not known | Not tested. No public interface for other apps found; short search. | Not tested. Samsung's pages found name the S24 and newer, some foldables and A models, not the S20 FE. |
| Parakeet TDT 0.6B v2, int8 | CPU | **Tested** (benchmark): see "S25 Ultra benchmark". | Not tested. Model file 652 MB. |
| Nemotron Speech Streaming 0.6B, int8 | CPU | **Tested** (benchmark): see "S25 Ultra benchmark". | Not tested. Model file 653 MB. |
| Parakeet, Nemotron | NPU | Not tested. Not on the sherpa-onnx list of ready NPU models. | No route found, see "NPU" |
| Whisper | CPU | **Tested** (benchmark): see "S25 Ultra benchmark". Base.en and Small.en, int8. | Not tested. Same. |
| Whisper | NPU | **Tested** (benchmark): see "S25 Ultra benchmark". Small, w8a16. NPU use proven. | No route found, see "NPU" |
| Any of the installable models | GPU | Not tested | Not tested |

**One engine has been shown to use the NPU: Whisper Small on the S25 Ultra.** No NPU use has been shown on the S20 FE.

## S25 Ultra benchmark

2026-12-23, a separate benchmark app (branch `experiment/834-asr-bench`, commit `88dda474`), not EvenSteven and not a call. Input: the 24 public LibriSpeech recordings described under "Comparison on a PC", as recorded and as phone-band copies (48 files, 403 words per version). **One run per engine.** The CPU engines that use sherpa-onnx had 4 threads.

| Engine | Word errors, recorded / phone band | Delay p50 / p95, ms | Processing seconds per second of audio | Model load, ms | App memory peak, MB | 60 s of silence |
|---|---|---|---|---|---|---|
| Parakeet TDT 0.6B v2 int8, CPU | 1.5 / 1.5 % | 242 / 479 (a) | 0.043 | 1410 | 1526 | no text |
| Nemotron 0.6B int8, CPU | 2.7 / 2.2 % | 459 / 1062 (b) | 0.117 | 1648 | 860 | no text |
| Whisper Small.en int8, CPU | 3.2 / 2.7 % | 1412 / 2840 (a) | 0.253 | 990 | 1293 | "you you you" |
| Moonshine Medium Streaming, CPU | 4.2 / 3.5 % | 830 / 1148 (b) | 0.334 | 322 | 824 | no text |
| Whisper Small w8a16, NPU | 6.2 / 6.2 % | 376 / 544 (a) | 0.060 | 662 | 228 (c) | "you you you" |
| Whisper Base.en int8, CPU | 6.9 / 7.7 % | 420 / 1129 (a) | 0.078 | 445 | 795 | "you you (buzzing)" |

The delays are not all the same measure, so do not rank them against each other:

- (a) Time to decode a finished recording. There is no pause detection; its wait would come on top.
- (b) The file was fed in real time. Moonshine: delay to its final text. Nemotron has no "final" event, so this is the time of the last text change.
- (c) Does not include memory held by the NPU driver.

Speed is not a clean comparison either. The engines ran one after another (NPU, Small.en, Moonshine, Base.en, Parakeet, Nemotron), so later ones started warm: Base.en, Parakeet and Nemotron began at about 36 to 37 °C battery temperature, the last two at Android thermal status 1. No engine was stopped by the 37 °C limit.

In scoring, "Mr", "Mrs" and "Dr" count as "mister", "missus" and "doctor", which is how the reference texts spell them.

Not measured on this phone: ML Kit Basic and Advanced (model not on the phone) and the Android on-device recogniser (language pack not on the phone).

## NPU

Our run on the S25 Ultra, Whisper Small (the multilingual model): the run's ONNX Runtime profile shows 52 encoder and 1235 decoder executions in the QNN provider, with only quantize and dequantize steps on the CPU (about 28 ms in total). Qualcomm's accelerator log shows a median of about 34 ms per encoder run and about 4 ms per decoder step. Small.en on the CPU is English only, so the accuracy gap between the two is not proven to come from the NPU version.

S25 Ultra: Qualcomm's own figures for Whisper Medium on "Snapdragon 8 Elite For Galaxy" are about 172 to 177 ms for the encoder and 23 to 24 ms per decoder step, on the NPU [1]. These are Qualcomm's numbers for parts of the model, not ours and not the delay a caller would see. An earlier Qualcomm AI Hub job for this project timed the Whisper Tiny encoder at 15.5 ms on an S25; that is also not a phone test of the whole chain.

S20 FE: the ready-made toolkits we checked start at newer chips.

| Toolkit | Oldest Snapdragon phone chip listed |
|---|---|
| sherpa-onnx on the NPU | SM8350 [2] |
| Google LiteRT on the NPU | SM8450 [3] |
| Qualcomm's Whisper Medium | Snapdragon 8 Gen 1 [1] |

The S20 FE does contain older Qualcomm libraries (SNPE, Hexagon). We did not look into converting a model for them, so this is "no ready route", not proof that it is impossible.

## Comparison on a PC

The same 24 public LibriSpeech recordings (403 words, 162 s, read aloud, English) went through each engine twice: as recorded, and as a phone-band copy (8 kHz, mu-law). This compares accuracy only, scored with the same "Mr" / "mister" rule as the phone. It uses PC versions of the models, whole files and no call.

| Engine | Word errors, as recorded | Word errors, phone band | Files with no text |
|---|---|---|---|
| Moonshine Medium Streaming | 3.5 % | 3.2 % | 0 of 48 |
| Nemotron Streaming 0.6B, int8 | 3.0 % | 3.0 % | 0 of 48 |
| Parakeet TDT 0.6B v2, int8 | not measured | not measured | |

With 403 words, one word is 0.25 %, so these differences are too small to rank the engines. Nemotron returned no text on one call recording on 2026-12-21. It returned text on all 48 files here, so the model itself works; the cause of the earlier failure is not known.

Parakeet: both runs with all 24 files at once were killed, probably for lack of memory (it had reached about 2.5 GB). Two later runs did not finish in time. No usable speed figures came out of these runs.

## Emulator

Moonshine on an x86_64 emulator without AVX2 (2026-12-21): two synthetic sentences without errors, first correct partial text after 1.0 to 1.2 s, final text after 3.0 to 3.3 s, model load 2.9 to 6.8 s, no text on 10 s of silence. One final event on 12 s of real speech ended in wrong words. Emulator speed says nothing about a phone.

## What the earlier work covered

The plan written on 2026-12-21 compared three engines only: Moonshine, ML Kit Basic and ML Kit Advanced. Whisper on CPU and NPU was a separate task; its phone tests were never done. We searched #834, the captions work notes, the work queue, the team board, the `feat/npu-transcripts-tap-spike` branch and the archived SIM experiment, and did not find a complete table of all engines. Chat histories were not searched in full.

## CPU route in the app (experimental, lab builds only)

Owner decision of 2026-12-27: capable phones without a supported NPU caption on the CPU (#834). Code: `CpuCaptions`.

- Model: sherpa-onnx Nemotron 3.5 ASR streaming 0.6B int8, 1120 ms chunk, 475 MB download, 682 MB installed, OpenMDW-1.1 (the same model and licence as the NPU pack, no NVIDIA cost agreement). 4 threads.
- Phones: arm64, Android 12 or later, about 6 GB of memory or more, chip without an NPU pack.
- Speed test once the model is there (`SpeechSpeedTest`, #1543): 9.7 s of computer speech on two streams at once, best of three rounds, at most 0.6 of real time. A warm phone can pass but not fail; a narrow miss is tested a second time. The result is stored and the test runs again when the app, the phone's software, the model, the test or the limit changes.
- Heat: warm (thermal status MODERATE or headroom 0.9) captions the other person only; hot (SEVERE or 1.0) pauses. Not yet tried on a phone.
- NNAPI is a named backend without a pack; the engine refuses it.

### Measured with the speed test

"Load" is processing time per time of speech with two people speaking; lower is faster. Run from the adb shell with `scripts/caption-capability-check.py` on 28 December 2026: nothing installed, no sound. Each figure is the best of three rounds.

| Phone | Route | Load, one figure per test | Battery |
|---|---|---|---|
| Galaxy S25 Ultra (SM8750) | NPU | 0.15, 0.14, 0.12, 0.12 | 20.5 to 21 C |
| Galaxy S25 Ultra (SM8750) | CPU, for comparison only | 0.13, 0.13 | 21 C |
| Galaxy S20 FE (SM8250) | CPU | 0.33, 0.33, 0.55, 0.48 | 30.8 to 32.5 C |
| OnePlus Nord N10 (Android 11) | CPU, for comparison only | 0.63, 0.67 | 24.8 to 25.8 C |

An S20 must always pass, so the limit of 0.6 lies just above its slowest test (0.55) and below the fastest test of the OnePlus (0.63). The S20 got slower during its four tests; heat or other work on the phone may be the cause, that was not separated. The gap is small: a miss on a warm phone does not count, and a narrow miss is tested a second time. A phone slower than a cool S20 (0.33) but under 0.6 passes. Not measured: the same test inside the app, and a phone between these two.

## Still to measure

The S20 FE has not been benchmarked. On the S25 Ultra: ML Kit, the Android recognisers, repeat runs, runs from a cool start, delay measured the same way for every engine, heat over a long call, and accuracy on real call audio.

## Sources

1. [Qualcomm, Whisper-Medium](https://huggingface.co/qualcomm/Whisper-Medium)
2. [sherpa-onnx, Qualcomm NPU](https://k2-fsa.github.io/sherpa/onnx/qnn/index.html) and [its model list](https://k2-fsa.github.io/sherpa/onnx/qnn/models.html).
3. [Google, LiteRT on Qualcomm NPU](https://developers.google.com/edge/litert/next/qualcomm)
4. [Google, ML Kit speech recognition](https://developers.google.com/ml-kit/genai/speech-recognition/android): supported phones and modes
5. [Samsung, Transcript Assist](https://www.samsung.com/za/support/mobile-devices/how-to-use-galaxy-ai-transcript-assist/)
6. Phone results: comments on #834 of 2026-12-22 (S20 FE); captions work notes of 2026-12-22 (S25 Ultra, build 4b96989e1); benchmark app run of 2026-12-23 (S25 Ultra)
