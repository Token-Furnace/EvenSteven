# SEAT BRIEF - lane sipcaptions (#834) proof - seat A: SPEECH CORPUS PREP + WER TOOLING

You are a free worker seat for the EvenSteven issue #834 lane `sipcaptions`, Moonshine x86_64 execution proof.

Run development over there, not on mobileTux: `es-ship run -- CMD` sends the project folder to the freest builder VM (pve2, pve-steveslaptop), runs CMD and returns output and results. Guide: /home/worf/development/android-worker-lab/es-ship/WHERE-TO-RUN.md .
Signing: build with es-ship, install with the deploy command; never touch a keystore or password, never sign by hand, never uninstall or clear data because of a signer mismatch: report it on the board (WHERE-TO-RUN.md, How to handle signing).

This is a SELF-CONTAINED WRITING job: do not modify repo code, do not run builds, do not use the network. You write two small Python files + a README in your own working folder.

## Input
Attached real speech recordings from the PUBLIC Moonshine repo test-assets (moonshine-ai/moonshine, MIT):
- two_cities_16k.wav - LibriVox reading of the opening of A Tale of Two Cities, already 16 kHz mono.
- endgame_nagg_nell.wav - Beckett's Endgame excerpt, 16 kHz mono.
- beckett.wav - another Beckett recording.
- intent.wav - short intent phrase recording.
No reference transcripts ship with these files, so treat them as REAL-SPEECH SANITY inputs only: you cannot listen, so do not invent a verbatim reference for them. The WER acceptance references come from TTS clips whose text is exact by construction (the lead generates them with piper/espeak on the builder; the text is the script).

## Outcome I need from you
1. `prep_speech.py` - a dependency-light Python 3 script (stdlib `wave`/`audioop`-free is fine; numpy is allowed if you justify it; no network) that:
   - reads a WAV (PCM 16-bit and IEEE float32, mono or multi-channel downmix),
   - trims leading/trailing near-silence with a documented threshold,
   - normalizes loudness to a documented target (RMS -20 dBFS is the proposal; state the exact formula, peak-clip safe),
   - resamples NOTHING itself: it must REFUSE (clear error) anything not 16 kHz rather than silently degrade - the builder's ffmpeg/sox step produces 16 kHz input,
   - writes 16 kHz mono PCM16 chunks of exactly 1280 samples (80 ms) to a raw `.pcm` file plus a JSON sidecar (duration, sample count, RMS dBFS, peak, sha256),
   - `--silence SECONDS` mode writes N seconds of zeros the same way (default 10).
   - CLI: `python3 prep_speech.py IN.wav --out OUT.pcm --json OUT.json [--silence]`.
2. `score_captions.py` - turn captured caption events into the proof numbers:
   - input: a JSON list of events `[{"type":"partial|final","text":..., "t_ms":..., "stream":...}]` (document the exact schema you expect; the lead's test writes this),
   - text normalization: lowercase, strip punctuation, collapse whitespace, expand nothing (document decisions),
   - WER by Levenshtein on normalized words (S/D/I counts + rate) vs a reference string,
   - latency to first CORRECT partial: capture start = t0 (documented as the timestamp of the first fed PCM chunk, passed as `--t0-ms`), first partial whose normalized token list STARTS WITH the reference's first two content words in order (content word = not in a small documented stopword list; print which two words it chose),
   - latency to final, and a per-event table.
   - CLI: `python3 score_captions.py events.json --reference "TEXT" --t0-ms 0`.
3. `README-speech-corpus.md` - provenance table of the attached WAVs (file, source repo, license, sample rate/channels/duration measured by reading the header - you may state durations you compute from file size/header math), the exact normalization/loudness definitions, and how the lead regenerates the TTS phrases on the builder (`ffmpeg`/`sox` commands to force 16 kHz mono PCM16, e.g. `sox in.wav -r 16000 -c 1 -b 16 out.wav`).

## Constraints
- Pure stdlib Python where practical; if you use numpy, say why and how to run without it.
- No network, no repo edits. Everything you produce goes in your working folder.
- Be exact: the lead runs these scripts unmodified on a builder and quotes their output as proof evidence.

## Deliverable
Write `RESULT-A.md` (<= 1 page) with: files produced, exact CLI examples, the normalization rules, the two content words rule, and any caveat. Deliver the three files as named above.
