#!/usr/bin/env python3
"""prep_speech.py - turn a speech WAV into 16 kHz mono PCM16 chunks for the Moonshine feeder.

Pipeline (exact order, all documented in README-speech-corpus.md):
  1. read WAV  -> float mono in [-1, 1)  (PCM16 int or IEEE float32, mono or multi-channel downmix)
  2. REFUSE anything that is not exactly 16000 Hz (this script NEVER resamples)
  3. trim leading/trailing near-silence   (peak threshold SILENCE_PEAK_DBFS, 10 ms windows)
  4. loudness normalise to RMS -20 dBFS   (exact formula below, peak-clip safe)
  5. write 16 kHz mono PCM16 LE chunks of exactly 1280 samples (80 ms) to OUT.pcm
  6. write JSON sidecar OUT.json (duration, sample count, RMS dBFS, peak, sha256, ...)

dBFS reference: 0 dBFS = full-scale square wave, i.e. int16 32768 (2**15) or float 1.0.
  dBFS(x) = 20*log10(|x| / 32768) for int16, 20*log10(|x| / 1.0) for float in [-1,1).
Normalisation exact formula (float domain, samples x_i in [-1,1) after trim):
  R  = 20*log10(rms(x))                       # input RMS dBFS, ref 1.0 FS
  g  = 10**((TARGET_DB - R)/20),  TARGET_DB = -20.0
  P  = max|x_i|
  C  = 32767/32768                            # clip safety ceiling
  if g*P > C: g = C/P                         # peak-clip safe cap: output peak <= C
  y_i = round(g * x_i * 32768), clipped to [-32768, 32767]
Silence trim: non-overlapping 10 ms windows (160 samples @16 kHz); a window is silent
iff its peak |x| <= A_sil = 10**(SILENCE_PEAK_DBFS/20); sample-level refine inside the
first/last non-silent window by the same amplitude threshold.
Pure stdlib Python 3 (no numpy, no audioop, no network).
"""
import argparse
import hashlib
import json
import math
import struct
import sys

CHUNK_SAMPLES = 1280          # 80 ms @ 16 kHz, exactly, per spec
TARGET_SAMPLE_RATE = 16000
TARGET_RMS_DBFS = -20.0       # loudness target (proposal in the seat brief)
SILENCE_PEAK_DBFS = -40.0     # near-silence peak threshold
SILENCE_WIN_MS = 10.0         # silence-detection window length
CLIP_CEILING = 32767.0 / 32768.0
SILENCE_DEFAULT_SECONDS = 10.0


class PrepError(Exception):
    pass


def dbfs_amp(db):
    return 10.0 ** (db / 20.0)


def read_wav(path):
    """Minimal RIFF/WAVE reader. Returns dict(fmt fields, samples float mono list [-1,1))."""
    try:
        raw = open(path, "rb").read()
    except OSError as e:
        raise PrepError("cannot read input WAV %s: %s" % (path, e))
    if len(raw) < 12 or raw[:4] != b"RIFF" or raw[8:12] != b"WAVE":
        raise PrepError("%s: not a RIFF/WAVE file" % path)
    fmt = None
    data = None
    off = 12
    end = len(raw)
    while off + 8 <= end:
        cid = raw[off:off + 4]
        (sz,) = struct.unpack_from("<I", raw, off + 4)
        body = off + 8
        nxt = body + sz + (sz & 1)          # chunks are word aligned
        if nxt > end + 1:
            nxt = end
        if cid == b"fmt ":
            if sz < 16:
                raise PrepError("%s: fmt chunk too small (%d bytes)" % (path, sz))
            (afmt, ch, rate, byte_rate, align, bits) = struct.unpack_from("<HHIIHH", raw, body)
            fmt = dict(afmt=afmt, ch=ch, rate=rate, byte_rate=byte_rate,
                       align=align, bits=bits, cb=raw[body + 16:body + sz])
        elif cid == b"data":
            if sz != 0xFFFFFFFF and body + sz > len(raw):
                raise PrepError("%s: truncated file: data chunk declares %d bytes, file has %d"
                                % (path, sz, len(raw) - body))
            data = raw[body:body + sz] if sz != 0xFFFFFFFF else raw[body:]
        off = nxt
    if fmt is None:
        raise PrepError("%s: no fmt chunk" % path)
    if data is None:
        data = b""
    return fmt, data


def fmt_samples(fmt, data, path):
    afmt = fmt["afmt"]
    ch = fmt["ch"]
    bits = fmt["bits"]
    if afmt == 1 and bits == 16:
        sampwidth = 2
    elif afmt == 3 and bits == 32:
        sampwidth = 4
    else:
        raise PrepError(
            "%s: unsupported audio format afmt=%d bits=%d (supported: PCM16 afmt=1 bits=16, "
            "IEEE float32 afmt=3 bits=32)" % (path, afmt, bits))
    if ch < 1:
        raise PrepError("%s: channel count %d < 1" % (path, ch))
    frame = ch * sampwidth
    if len(data) % frame != 0:
        raise PrepError("%s: data size %d not a multiple of frame %d" % (path, len(data), frame))
    n = len(data) // frame
    if afmt == 1:
        vals = struct.unpack("<%dh" % (n * ch), data)
        frames = [vals[i * ch:(i + 1) * ch] for i in range(n)]
        mono = [sum(f) / float(ch) / 32768.0 for f in frames]
    else:
        vals = struct.unpack("<%df" % (n * ch), data)
        frames = [vals[i * ch:(i + 1) * ch] for i in range(n)]
        mono = [sum(f) / float(ch) for f in frames]
    return mono, ch, afmt


def trim_silence(x, amp_sil):
    """Trim leading/trailing near-silence. Returns (start, end) sample indices (end exclusive)."""
    n = len(x)
    if n == 0:
        return 0, 0
    w = max(1, int(round(SILENCE_WIN_MS * TARGET_SAMPLE_RATE / 1000.0)))  # 160 @16k
    win_silent = []
    for i in range(0, n, w):
        blk = x[i:i + w]
        win_silent.append(max(abs(v) for v in blk) <= amp_sil)
    idx = [i for i, s in enumerate(win_silent) if not s]
    if not idx:
        return 0, 0
    first, last = idx[0], idx[-1]
    lo = first * w
    hi = min(n, (last + 1) * w)
    start = lo
    for s in range(lo, min(lo + w, n)):
        if abs(x[s]) > amp_sil:
            start = s
            break
    end = hi
    for e in range(hi - 1, max(lo - 1, hi - w - 1), -1):
        if abs(x[e]) > amp_sil:
            end = e + 1
            break
    return start, end


def main(argv=None):
    ap = argparse.ArgumentParser(
        prog="prep_speech.py",
        description="Convert a speech WAV to 16 kHz mono PCM16 1280-sample chunks (raw .pcm) + JSON sidecar.")
    ap.add_argument("in_wav", help="input WAV (PCM16 or IEEE float32, mono or multi-channel)")
    ap.add_argument("--out", required=True, help="output raw PCM16 file (.pcm)")
    ap.add_argument("--json", required=True, help="output JSON sidecar path")
    ap.add_argument("--silence", nargs="?", const=SILENCE_DEFAULT_SECONDS, type=float, default=None,
                    metavar="SECONDS",
                    help="write N seconds of zeros instead of reading the input (default 10 when flag bare)")
    args = ap.parse_args(argv)

    if args.silence is not None:
        n_sec = float(args.silence)
        if n_sec < 0:
            raise PrepError("--silence SECONDS must be >= 0")
        total = int(round(n_sec * TARGET_SAMPLE_RATE))
        mono = [0.0] * total
        gain_db = None
        trim = None
        in_info = dict(input_file=args.in_wav, ignored_in_silence_mode=True)
    else:
        fmt, data = read_wav(args.in_wav)
        rate = fmt["rate"]
        if rate != TARGET_SAMPLE_RATE:
            raise PrepError(
                "REFUSED: %s sample rate %d Hz != %d Hz; this script never resamples - "
                "re-encode to 16 kHz first (builder ffmpeg/sox step)" % (args.in_wav, rate, TARGET_SAMPLE_RATE))
        mono, ch, afmt = fmt_samples(fmt, data, args.in_wav)
        amp_sil = dbfs_amp(SILENCE_PEAK_DBFS)
        s0, s1 = trim_silence(mono, amp_sil)
        if s1 - s0 <= 0:
            raise PrepError("%s: input is entirely near-silence below %.1f dBFS peak; nothing to write"
                            % (args.in_wav, SILENCE_PEAK_DBFS))
        mono = mono[s0:s1]
        peak = max(abs(v) for v in mono) if mono else 0.0
        rms = math.sqrt(sum(v * v for v in mono) / len(mono)) if mono else 0.0
        r_db = 20.0 * math.log10(rms) if rms > 0 else float("-inf")
        g = 10.0 ** ((TARGET_RMS_DBFS - r_db) / 20.0) if rms > 0 else 0.0
        if g * peak > CLIP_CEILING:
            g = CLIP_CEILING / peak
        gain_db = 20.0 * math.log10(g) if g > 0 else float("-inf")
        trim = dict(start_sample=s0, end_sample_exclusive=s1)
        in_info = dict(input_file=args.in_wav, channels_in=ch,
                       format_in=("PCM16" if afmt == 1 else "IEEE_FLOAT32"),
                       sample_rate_in=rate)
        # apply gain
        mono = [v * g for v in mono]

    # quantise active samples to int16 LE; stats over ACTIVE samples only (zero pad excluded)
    total = len(mono)
    ivals = []
    for v in mono:
        iv = int(round(v * 32768.0))
        ivals.append(max(-32768, min(32767, iv)))
    rms_out = math.sqrt(sum(v * v for v in ivals) / len(ivals)) if ivals else 0.0
    peak_out = max(abs(v) for v in ivals) if ivals else 0
    rms_db = 20.0 * math.log10(rms_out / 32768.0) if rms_out > 0 else float("-inf")
    peak_db = 20.0 * math.log10(peak_out / 32768.0) if peak_out > 0 else float("-inf")
    # chunk exactly CHUNK_SAMPLES, zero-pad final chunk, write raw PCM16 LE
    nchunks = (total + CHUNK_SAMPLES - 1) // CHUNK_SAMPLES if total else 0
    padded_total = nchunks * CHUNK_SAMPLES
    out = bytearray()
    h = hashlib.sha256()
    for c in range(nchunks):
        seg = ivals[c * CHUNK_SAMPLES:(c + 1) * CHUNK_SAMPLES]
        seg = seg + [0] * (CHUNK_SAMPLES - len(seg))
        blk = struct.pack("<%dh" % CHUNK_SAMPLES, *seg)
        out.extend(blk)
        h.update(blk)

    def jnum(v):
        return None if (v == float("inf") or v == float("-inf") or math.isnan(v)) else round(v, 6)

    sidecar = {
        "input": in_info,
        "silence_mode_seconds": args.silence if args.silence is not None else None,
        "trim": trim,
        "gain_db": jnum(gain_db) if gain_db is not None else None,
        "target_rms_db_fs": TARGET_RMS_DBFS,
        "chunk_samples": CHUNK_SAMPLES,
        "chunk_ms": int(CHUNK_SAMPLES * 1000 // TARGET_SAMPLE_RATE),
        "sample_rate": TARGET_SAMPLE_RATE,
        "num_chunks": nchunks,
        "duration_s": round(padded_total / float(TARGET_SAMPLE_RATE), 6),
        "sample_count": padded_total,
        "active_samples": total,
        "active_duration_s": round(total / float(TARGET_SAMPLE_RATE), 6),
        "final_chunk_zero_padded": bool(total % CHUNK_SAMPLES),
        "rms_db_fs": jnum(rms_db),
        "peak_db_fs": jnum(peak_db),
        "sha256": h.hexdigest(),
    }
    with open(args.out, "wb") as f:
        f.write(bytes(out))
    with open(args.json, "w") as f:
        json.dump(sidecar, f, indent=2)
        f.write("\n")
    print("prep_speech: wrote %s chunks=%d samples=%d duration_s=%.6f rms_db_fs=%s peak_db_fs=%s sha256=%s"
          % (args.out, nchunks, padded_total, padded_total / float(TARGET_SAMPLE_RATE),
             sidecar["rms_db_fs"], sidecar["peak_db_fs"], h.hexdigest()[:16]))
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except PrepError as e:
        sys.stderr.write("error: %s\n" % e)
        sys.exit(1)
    except Exception as e:  # unexpected, still a clear failure
        sys.stderr.write("error: unexpected %s: %s\n" % (type(e).__name__, e))
        sys.exit(1)
EOF