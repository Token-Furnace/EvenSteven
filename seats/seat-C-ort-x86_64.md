# SEAT BRIEF - lane sipcaptions (#834) proof - seat C: ORT ON X86_64 ANDROID EMULATOR RISK

You are a free worker seat for the EvenSteven issue #834 lane `sipcaptions`, Moonshine x86_64 execution proof.

Run development over there, not on mobileTux: `es-ship run -- CMD` sends the project folder to the freest builder VM (pve2, pve-steveslaptop), runs CMD and returns output and results. Guide: /home/worf/development/android-worker-lab/es-ship/WHERE-TO-RUN.md .
Signing: build with es-ship, install with the deploy command; never touch a keystore or password, never sign by hand, never uninstall or clear data because of a signer mismatch: report it on the board (WHERE-TO-RUN.md, How to handle signing).

This is a RESEARCH/REASONING job from your own knowledge: do not use the network, do not run builds, do not modify code.

## Context (public facts only)
A third-party Android AAR (`ai.moonshine:moonshine-voice:0.1.6`, MIT) vendors a CPU-only ONNX Runtime 1.23.2 and ships `x86_64` native libraries for Android (NDK r28c). We must prove it actually RUNS on an x86_64 Android emulator (Android 15/16 image, x86_64, host is a Proxmox VM - nested virtualization may or may not be available; the emulator may run with KVM or fall back to software TCG). The models are ONNX flatbuffers (encoder/decoder/cross_kv/adapter/frontend), run on CPU only.

## Outcome I need from you
A risk brief that tells the lead what to expect and how to interpret failures:
1. ONNX Runtime x86_64 Android: known CPU feature requirements of ORT's x86_64 MLAS kernels (SSE4.2? AVX? AVX2? FMA?) and what happens at load/run time when the emulator CPU lacks them (illegal instruction vs fallback). Which ORT versions enabled AVX by default on Android x86_64?
2. Android emulator specifics: which CPU flags a qemu x86_64 Android emulator exposes with KVM vs TCG (SSSE3, SSE4.2, AVX, AVX2?), and the practical consequences for ORT and for a 245M-parameter streaming model (rough RTF expectations on TCG vs KVM).
3. Failure signatures to capture in logcat (SIGILL, dlopen errors, ORT provider errors, unresolved symbols) and what each would mean.
4. A decision table: if the emulator has KVM -> expected; if TCG and ORT requires AVX -> expected failure mode; if TCG and ORT falls back to SSE -> expected slow but working. Give concrete RTF order-of-magnitude guesses for each, labeled clearly as GUESSES.
5. What to measure first to de-risk fast (e.g. a tiny ORT session or the model load alone before streaming), and the exact logcat filters to use.
6. Any public knowledge of Moonshine (245M Medium Streaming) running on x86_64 desktop vs emulator performance, if you know it; label INFERRED/GUESS.

## Constraints
- Separate VERIFIED-from-knowledge, INFERRED and GUESS clearly. No invented numbers presented as facts.
- No network.

## Deliverable
Write `RESULT-C.md` with sections 1-6. <= 2 pages, dense.
