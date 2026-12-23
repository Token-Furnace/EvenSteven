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
| Moonshine Medium Streaming | CPU | **Tested, partly.** One call: 15 final lines from the far side, no gaps. Own side, accuracy, delay, speed, memory and heat not measured. | **Tested, partly.** Text in both directions, in separate calls. Silence gave no text. First decode 5.7 s after start; the start of the call was lost. App memory 911 MB. One CPU reading: 96.5 % of one core. Accuracy, delay and speed not measured. |
| Moonshine | GPU, NPU | Not tested. No ready build found. | Not tested. No ready build found. |
| ML Kit Basic | not documented by Google | Not tested. Meets the API 31 minimum. | Not tested. Meets the API 31 minimum. |
| ML Kit Advanced (Gemini Nano) | not documented by Google | Not tested. Google lists the chip but does not name the S25. `checkStatus()` on the phone decides. | **Failed**: `BINDING_FAILURE`, AICore is not on the phone. The chip is not on Google's list. |
| Android `SpeechRecognizer`, Google service | not known | Not tested | Not tested |
| Android `SpeechRecognizer`, Android System Intelligence | not known | Not tested | Not tested |
| Live Transcribe app | not known | Not tested. No public interface found for feeding it call audio. | Not tested. Same. |
| Samsung Transcript Assist (Galaxy AI) | not known | Not tested. No public interface for other apps found; short search. | Not tested. Samsung's pages found name the S24 and newer, some foldables and A models, not the S20 FE. |
| Parakeet TDT 0.6B v2, int8 | CPU | Not tested. Model file 652 MB. | Not tested. Model file 652 MB. |
| Nemotron Speech Streaming 0.6B, int8 | CPU | Not tested. Model file 653 MB. | Not tested. Model file 653 MB. |
| Parakeet, Nemotron | NPU | Not tested. Not on the sherpa-onnx list of ready NPU models. | No route found, see "NPU" |
| Whisper | CPU | Not tested. An Android library was built, never run on a phone. | Not tested. Same. |
| Whisper | NPU | Not tested on our phone. Qualcomm publishes builds and timings for this chip. | No route found, see "NPU" |
| Any of the installable models | GPU | Not tested | Not tested |

**No engine has been shown to use the NPU on either phone.**

## NPU

S25 Ultra: Qualcomm's own figures for Whisper Medium on "Snapdragon 8 Elite For Galaxy" are about 172 to 177 ms for the encoder and 23 to 24 ms per decoder step, on the NPU [1]. These are Qualcomm's numbers for parts of the model, not ours and not the delay a caller would see. An earlier Qualcomm AI Hub job for this project timed the Whisper Tiny encoder at 15.5 ms on an S25; that is also not a phone test of the whole chain.

S20 FE: the ready-made toolkits we checked start at newer chips.

| Toolkit | Oldest Snapdragon phone chip listed |
|---|---|
| sherpa-onnx on the NPU | SM8350 [2] |
| Google LiteRT on the NPU | SM8450 [3] |
| Qualcomm's Whisper Medium | Snapdragon 8 Gen 1 [1] |

The S20 FE does contain older Qualcomm libraries (SNPE, Hexagon). We did not look into converting a model for them, so this is "no ready route", not proof that it is impossible.

## Comparison on a PC

The same 24 public LibriSpeech recordings (403 words, 162 s, read aloud, English) went through each engine twice: as recorded, and as a phone-band copy (8 kHz, mu-law). This compares accuracy only. It uses PC versions of the models, whole files and no call.

| Engine | Word errors, as recorded | Word errors, phone band | Files with no text |
|---|---|---|---|
| Moonshine Medium Streaming | 3.7 % | 4.2 % | 0 of 48 |
| Nemotron Streaming 0.6B, int8 | 3.7 % | 3.7 % | 0 of 48 |
| Parakeet TDT 0.6B v2, int8 | not measured | not measured | |

With 403 words, one word is 0.25 %, so these differences are too small to rank the engines. Nemotron returned no text on one call recording on 2026-12-21. It returned text on all 48 files here, so the model itself works; the cause of the earlier failure is not known.

Parakeet: both runs with all 24 files at once were killed, probably for lack of memory (it had reached about 2.5 GB). Two later runs did not finish in time. No usable speed figures came out of these runs.

## Emulator

Moonshine on an x86_64 emulator without AVX2 (2026-12-21): two synthetic sentences without errors, first correct partial text after 1.0 to 1.2 s, final text after 3.0 to 3.3 s, model load 2.9 to 6.8 s, no text on 10 s of silence. One final event on 12 s of real speech ended in wrong words. Emulator speed says nothing about a phone.

## What the earlier work covered

The plan written on 2026-12-21 compared three engines only: Moonshine, ML Kit Basic and ML Kit Advanced. Whisper on CPU and NPU was a separate task; its phone tests were never done. We searched #834, the captions work notes, the work queue, the team board, the `feat/npu-transcripts-tap-spike` branch and the archived SIM experiment, and did not find a complete table of all engines. Chat histories were not searched in full.

## Still to measure

A separate benchmark app, which does not replace EvenSteven, is being built to feed the same files into every engine on both phones. For each engine it records word errors, delay (p50 and p95), processing time per second of audio, load time, memory, heat and invented text on silence. A cell may say NPU only with evidence from the run itself.

## Sources

1. [Qualcomm, Whisper-Medium](https://huggingface.co/qualcomm/Whisper-Medium)
2. [sherpa-onnx, Qualcomm NPU](https://k2-fsa.github.io/sherpa/onnx/qnn/index.html) and [its model list](https://k2-fsa.github.io/sherpa/onnx/qnn/models.html).
3. [Google, LiteRT on Qualcomm NPU](https://developers.google.com/edge/litert/next/qualcomm)
4. [Google, ML Kit speech recognition](https://developers.google.com/ml-kit/genai/speech-recognition/android): supported phones and modes
5. [Samsung, Transcript Assist](https://www.samsung.com/za/support/mobile-devices/how-to-use-galaxy-ai-transcript-assist/)
6. Phone results: comments on #834 of 2026-12-22 (S20 FE); captions work notes of 2026-12-22 (S25 Ultra, build 4b96989e1)
