# Speech corpus prep + WER tooling — lane `sipcaptions` (#834), seat A

Two scripts (`prep_speech.py`, `score_captions.py`) and the sanity WAVs live in this folder.
Everything is pure Python 3 stdlib (3.13 tested); no numpy, no audioop, no network.

## 1. Provenance of the attached WAVs (header facts measured locally)

All four files: RIFF/WAVE, format 1 (PCM) unless noted, chunk walk done with a stdlib parser.
"Duration" = data-chunk bytes / byte-rate (header math, not playback).

| file | source repo (per brief) | license | sr (Hz) | ch | bits | data bytes | frames | duration (s) | embedded metadata |
|---|---|---|---|---|---|---|---|---|---|
| `two_cities_16k.wav` | moonshine-ai/moonshine test-assets | repo MIT; embedded `ICMT` = "CC Zero Licensed" (CC0) | 16000 | 1 | 16 | 1419972 | 709986 | 44.374125 | LIST/INFO: title "A Tale of Two Cities Introduction", artist "Pete Warden", year 2024, genre Audiobook |
| `endgame_nagg_nell.wav` | moonshine-ai/moonshine test-assets | repo MIT (no embedded license chunk) | **24000** | 1 | 16 | 1357308 | 678654 | 28.277250 | none |
| `beckett.wav` | moonshine-ai/moonshine test-assets | repo MIT (no embedded license chunk) | 16000 | 1 | 16 | 318828 | 159414 | 9.963375 | LIST/INFO `ISFT` = "Lavf58.76.100 (libsndfile-1.0.31)" |
| `intent.wav` | moonshine-ai/moonshine test-assets | repo MIT (no embedded license chunk) | 16000 | 1 | 16 | 659480 | 329740 | 20.608750 | none |

**Caveat:** `endgame_nagg_nell.wav` measures **24 kHz** in its `fmt ` chunk (`0x5dc0`), not 16 kHz as the brief states.
`prep_speech.py` therefore REFUSES it as-is (by design). Re-encode first with the builder step below
(verified locally: `ffmpeg -i endgame_nagg_nell.wav -ar 16000 -ac 1 -c:a pcm_s16le out.wav` → 16000 Hz mono 16-bit,
452436 frames = 28.277250 s, then `prep_speech.py` accepts it).
These files have **no reference transcripts** — real-speech sanity inputs only; WER acceptance numbers come from the lead's TTS clips.

## 2. `prep_speech.py IN.wav --out OUT.pcm --json OUT.json [--silence [SECONDS]]`

Pipeline order: read → **refuse non-16 kHz** → trim near-silence → normalise → chunk/write.

- **Read**: RIFF/WAVE, PCM16 (`afmt=1 bits=16`) or IEEE float32 (`afmt=3 bits=32`), mono or multi-channel.
  Downmix = equal-weight average of channels, computed in float after `/32768` for int16 (float32 used as-is, ref 1.0 FS).
  Anything else (`afmt=1 bits=8/24`, `afmt=3 bits=64`, format 0xFFFE, …) → clear error, exit 1.
- **Refuse resampling**: sample rate must be exactly **16000 Hz**, else
  `error: REFUSED: <file> sample rate 24000 Hz != 16000 Hz; this script never resamples - re-encode to 16 kHz first (builder ffmpeg/sox step)`, exit 1.
- **Silence trim** (documented threshold): `SILENCE_PEAK_DBFS = -40.0` peak → amplitude `10^(-40/20) = 0.01` FS.
  Non-overlapping 10 ms windows (160 samples @16 kHz); a window is silent iff its peak |x| ≤ 0.01 FS;
  sample-level refine inside the first/last non-silent window by the same amplitude.
  All-silent input → clear error, exit 1. Trim bounds land in the sidecar (`trim.start_sample`, `trim.end_sample_exclusive`).
- **Loudness normalisation**, target RMS **-20 dBFS**, peak-clip safe (exact formula; float samples x_i ∈ [-1,1) after trim):
  - dBFS ref: int16 32768 = 2^15 (0 dBFS = full-scale square wave); float 1.0.
  - `R = 20*log10(rms(x))`, `g = 10**((TARGET - R)/20)` with `TARGET = -20.0` dBFS.
  - `P = max|x_i|`, `C = 32767/32768`; **if `g*P > C` then `g = C/P`** (peak-clip safe cap; output peak ≤ 32767/32768 FS, never clips).
  - quantise `y_i = round(g * x_i * 32768)` clipped to [-32768, 32767].
  - No DC filter, no companding, no `expand nothing`-style text ops (audio domain: no expansion/compression).
  - Sidecar reports achieved `rms_db_fs`/`peak_db_fs` of the **active samples** (zero pad excluded); when the cap binds,
    RMS falls short of -20 dBFS and `peak_db_fs = -0.000265` dBFS (32767).
- **Output**: raw `.pcm` = 16 kHz mono PCM16 **little-endian**, contiguous stream of chunks of **exactly 1280 samples (80 ms)**,
  2560 bytes/chunk; final chunk zero-padded to 1280 (`final_chunk_zero_padded`, `active_samples` = unpadded count).
- **JSON sidecar** keys: `input{file,channels_in,format_in,sample_rate_in}`, `silence_mode_seconds`, `trim`,
  `gain_db`, `target_rms_db_fs`, `chunk_samples` 1280, `chunk_ms` 80, `sample_rate` 16000, `num_chunks`,
  `duration_s` (padded stream), `sample_count` (padded, multiple of 1280), `active_samples`, `active_duration_s`,
  `final_chunk_zero_padded`, `rms_db_fs`, `peak_db_fs`, `sha256` (SHA-256 of the `.pcm` bytes). All-zero stream → `rms_db_fs`/`peak_db_fs` = `null` (mathematically −∞ dBFS).
- **`--silence [SECONDS]`** (bare flag = default **10** s): writes N seconds of zeros through the same chunker/sidecar;
  input file is not read (sidecar `input.ignored_in_silence_mode=true`). Stream padded to whole chunks, so e.g. `--silence 3` → 38 chunks, 48640 samples, duration_s 3.04 s; default 10 s is exact (125 chunks, 160000 samples).
- Exit 0 on success; nonzero + `error: …` on stderr otherwise.

## 3. `score_captions.py events.json --reference "TEXT" [--t0-ms 0]`

**Event schema (exact, required keys, hard errors otherwise)** — top-level JSON **array**:
`[{"type":"partial|final","text":"<str>","t_ms":<number ms>,"stream":"<str>"}, …]`.
`type` ∈ {partial, final} only; `text` str (may be empty); `t_ms` int/float ms; `stream` str. Unknown type/missing key/wrong type → exit 1.

**Normalisation** (reference and every caption, fixed order): 1. lowercase (`str.lower()`); 2. **strip punctuation** = delete every char whose Unicode category starts with `P` (apostrophes and hyphens go too: `don't`→`dont`, `well-known`→`wellknown`, em-dash removed); 3. **collapse whitespace** = tokenize on whitespace runs (`.split()`), join single spaces; 4. **expand nothing** = no contraction expansion, no numbers→words, no case folding beyond lowercase. Tokens = normalized word list.

**WER**: Levenshtein on normalized word lists (hyp vs ref), DP backtrace counting **S** substitutions, **D** deletions (ref word missing), **I** insertions (extra hyp word); diagonal preferred on ties (one optimal alignment). `dist = S+D+I`; `WER% = 100*(S+D+I)/len(ref_words)`. Table prints S/D/I/wer% per event; headline `wer_final_pct` = WER of the **first final** event's caption.

**First-two-content-words rule** ("first CORRECT partial"): content word = normalized token not in the documented stopword list
`a an and are as at be but by for from has have he her his i in is it its of on or that the their them then there these this to was were will with you your`.
Take the reference's first two content words in order → `c1 c2` (printed as `words_chosen=[c1,c2]`; stopwords skipped, e.g. ref "the quick brown…" → `['quick','brown']`).
A partial is CORRECT iff its normalized token list **starts with** `[c1, c2]` exactly at positions 0 and 1, in order (literal prefix; a leading stopword such as "the quick…" does NOT match when c1=quick).
First such partial in **file order** wins; latency `= t_ms - t0_ms`.

**Latencies**: `t0` = `--t0-ms` = timestamp of the first fed PCM chunk (capture start), default 0.
`latency_ms = event.t_ms - t0_ms` per event; `latency_first_correct_partial_ms`, `latency_final_ms` (first final event).
Missing final → `wer_final_pct=null … (no final event)`, `latency_final_ms=null`, exit 0 with a note.
Reference with <2 content words → exit 1 (rule undefined).
`stream` is recorded per event and shown in the table but does not filter scoring (single-stream assumption; file order).

## 4. Regenerating the TTS phrases on the builder (force 16 kHz mono PCM16)

Lead generates the phrase with piper/espeak (text is the script, exact by construction), then force 16 kHz mono PCM16:

```
sox in.wav -r 16000 -c 1 -b 16 -e signed-integer out.wav        # example from the brief (+explicit -e)
ffmpeg -i in.wav -ar 16000 -ac 1 -c:a pcm_s16le out.wav        # verified locally, see §1 caveat
```

`-ar 16000 -ac 1 -c:a pcm_s16le` forces rate/channels/encoding; sox `-r 16000 -c 1 -b 16 -e signed-integer` likewise.
After this step every clip is 16 kHz mono PCM16, which `prep_speech.py` accepts (it refuses anything else on purpose).
