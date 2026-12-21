#!/usr/bin/env python3
"""lab-score.py - #845 lab WAV scoring, standard library only.

Subcommands
  generate OUT.wav [--seconds 3] [--rate 8000] [--seed 7]
      Deterministic voice-like pattern (syllable bursts, formant-ish
      harmonics, pauses): the same seed always writes the same file.
  correlate SRC REC [--threshold 0.5] [--max-lag 2.0] [--window-ms 10]
      RMS-envelope cross-correlation of the recorded downlink against the
      source script, searching lag in -max-lag..+max-lag (default +/-2 s)
      so codec/stream delay does not matter. Prints one result line and
      exits 0 on PASS, 1 on FAIL. Sample rates may differ: envelopes are
      time-based (one value per window-ms), not sample-based.
  transcribe REC [--script FILE | --script-text TEXT]
                [--transcript FILE] [--parakeet-cmd CMD] [--max-wer 0.25]
      Runs Parakeet (if available) on REC, or grades an existing
      --transcript, and diffs the words against the script text. Never
      invents a transcript: with no Parakeet it prints NOT-RUN and exits 3.
      CMD receives the WAV path substituted for {input} (or appended) and
      must print the transcript on stdout.
  selftest
      Synthetic-WAV checks: identical -> PASS ~1.0, shifted by 1.5 s ->
      PASS at that lag, unrelated -> FAIL. Exit 0 only when all match.

No device, no Android and no third-party package is needed here; the adb
harness is scripts/lab-wav-verify.sh.
"""

import argparse
import math
import os
import shlex
import shutil
import struct
import subprocess
import sys
import tempfile
import wave


# --------------------------------------------------------------------- WAV I/O

def read_wav(path):
    """(sample_rate, mono float samples in -1..1) for PCM 8/16/24/32-bit WAV."""
    with wave.open(path, "rb") as w:
        rate = w.getframerate()
        channels = w.getnchannels()
        width = w.getsampwidth()
        frames = w.getnframes()
        raw = w.readframes(frames)
    if width == 1:
        values = [(b - 128) / 128.0 for b in raw]
    elif width == 2:
        values = [v / 32768.0 for v in struct.unpack("<%dh" % (len(raw) // 2), raw)]
    elif width == 3:
        values = []
        for i in range(0, len(raw) - 2, 3):
            v = raw[i] | (raw[i + 1] << 8) | (raw[i + 2] << 16)
            if v & 0x800000:
                v -= 0x1000000
            values.append(v / 8388608.0)
    elif width == 4:
        values = [v / 2147483648.0 for v in struct.unpack("<%di" % (len(raw) // 4), raw)]
    else:
        raise SystemExit("unsupported WAV sample width %d: %s" % (width, path))
    if channels > 1:
        values = [
            sum(values[i:i + channels]) / channels
            for i in range(0, len(values), channels)
        ]
    return rate, values


def write_wav(path, samples, rate):
    data = b"".join(
        struct.pack("<h", max(-32768, min(32767, int(round(s * 32767)))))
        for s in samples
    )
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(data)


# ------------------------------------------------------------------ generator

class _Lcg:
    """Tiny deterministic xorshift32 generator (no random module state)."""

    def __init__(self, seed):
        self.state = ((seed ^ 0x9E3779B9) * 2654435761 + 1) & 0xFFFFFFFF or 0x1

    def random(self):
        x = self.state
        x ^= (x << 13) & 0xFFFFFFFF
        x ^= x >> 17
        x ^= (x << 5) & 0xFFFFFFFF
        self.state = x or 0x1
        return self.state / 0xFFFFFFFF


def generate_pattern(seconds=3.0, rate=8000, seed=7):
    """Voice-like: voiced syllable bursts with moving pitch/formants, then a pause."""
    rng = _Lcg(seed)
    total = int(seconds * rate)
    out = [0.0] * total
    t = 0
    while t < total:
        # At tiny --rate both can round to 0 and t would never advance.
        dur = max(1, int(rate * (0.09 + 0.08 * rng.random())))
        gap = max(0, int(rate * (0.04 + 0.09 * rng.random())))
        f0 = 110.0 + 60.0 * rng.random()
        f1 = 500.0 + 500.0 * rng.random()
        f2 = 1200.0 + 900.0 * rng.random()
        for i in range(dur):
            if t + i >= total:
                break
            tt = i / rate
            env = math.sin(math.pi * i / dur) ** 2  # smooth attack and decay
            sample = (
                0.6 * math.sin(2 * math.pi * f0 * tt)
                + 0.3 * math.sin(2 * math.pi * f1 * tt)
                + 0.15 * math.sin(2 * math.pi * f2 * tt)
            )
            out[t + i] = 0.35 * env * sample
        t += dur + gap
    return out


# ------------------------------------------------------------------ correlation

def envelope(samples, rate, window_ms=10):
    win = max(1, int(round(rate * window_ms / 1000.0)))
    return [
        math.sqrt(sum(x * x for x in samples[i:i + win]) / win)
        for i in range(0, len(samples) - win + 1, win)
    ]


def pearson(a, b):
    n = len(a)
    if n == 0:
        return None
    ma = sum(a) / n
    mb = sum(b) / n
    va = sum((x - ma) ** 2 for x in a)
    vb = sum((y - mb) ** 2 for y in b)
    if va <= 0.0 or vb <= 0.0:
        return None
    return sum((x - ma) * (y - mb) for x, y in zip(a, b)) / math.sqrt(va * vb)


def best_lag(src_env, rec_env, max_lag, min_overlap):
    """Best Pearson score and lag in windows; lag>0 means REC lags SRC."""
    best_score, best_lag = None, 0
    for lag in range(-max_lag, max_lag + 1):
        if lag >= 0:
            a, b = src_env, rec_env[lag:]
        else:
            a, b = src_env[-lag:], rec_env
        n = min(len(a), len(b))
        if n < min_overlap:
            continue
        score = pearson(a[:n], b[:n])
        if score is None:
            continue
        if best_score is None or score > best_score:
            best_score, best_lag = score, lag
    return best_score, best_lag


def correlate(src_path, rec_path, threshold=0.5, max_lag_s=2.0, window_ms=10):
    if window_ms <= 0:
        print("correlate: --window-ms must be > 0")
        return 2
    src_rate, src = read_wav(src_path)
    rec_rate, rec = read_wav(rec_path)
    src_env = envelope(src, src_rate, window_ms)
    rec_env = envelope(rec, rec_rate, window_ms)
    max_lag = int(round(max_lag_s * 1000.0 / window_ms))
    min_overlap = max(10, min(len(src_env), len(rec_env)) // 2)
    score, lag = best_lag(src_env, rec_env, max_lag, min_overlap)
    if score is None:
        print("correlation=NOT-SCORED (empty or silent input)")
        print("src=%s rec=%s windows=%d/%d" % (src_path, rec_path, len(src_env), len(rec_env)))
        print("FAIL")
        return 1
    lag_ms = lag * window_ms
    verdict = "PASS" if score >= threshold else "FAIL"
    print(
        "correlation=%.3f lag_ms=%+d threshold=%.3f %s"
        % (score, lag_ms, threshold, verdict)
    )
    print(
        "src=%s (%d Hz, %d windows) rec=%s (%d Hz, %d windows)"
        % (src_path, src_rate, len(src_env), rec_path, rec_rate, len(rec_env))
    )
    return 0 if verdict == "PASS" else 1


# --------------------------------------------------------------- transcript

def normalize_words(text):
    chars = [ch if (ch.isalnum() or ch.isspace()) else " " for ch in text.lower()]
    return "".join(chars).split()


def word_diff(expected, heard):
    """(wer, substitutions, deletions, insertions, expected_n, heard_n)."""
    exp = normalize_words(expected)
    hrd = normalize_words(heard)
    m, n = len(exp), len(hrd)
    dist = [[0] * (n + 1) for _ in range(m + 1)]
    for i in range(1, m + 1):
        dist[i][0] = i
    for j in range(1, n + 1):
        dist[0][j] = j
    for i in range(1, m + 1):
        for j in range(1, n + 1):
            cost = 0 if exp[i - 1] == hrd[j - 1] else 1
            dist[i][j] = min(
                dist[i - 1][j - 1] + cost,
                dist[i - 1][j] + 1,
                dist[i][j - 1] + 1,
            )
    substitutions = deletions = insertions = 0
    i, j = m, n
    while i > 0 or j > 0:
        if i > 0 and j > 0 and dist[i][j] == dist[i - 1][j - 1] + (0 if exp[i - 1] == hrd[j - 1] else 1):
            if exp[i - 1] != hrd[j - 1]:
                substitutions += 1
            i -= 1
            j -= 1
        elif i > 0 and dist[i][j] == dist[i - 1][j] + 1:
            deletions += 1
            i -= 1
        else:
            insertions += 1
            j -= 1
    # Uncapped: many insertions can push WER above 1.0; a cap would let a
    # completely wrong transcript pass --max-wer 1.0.
    wer = dist[m][n] / max(m, 1)
    return wer, substitutions, deletions, insertions, m, n


def parakeet_command(explicit):
    if explicit:
        return explicit
    env = os.environ.get("PARAKEET_CMD")
    if env:
        return env
    exe = shutil.which("parakeet")
    return exe if exe else None


def run_parakeet(cmd, wav_path):
    # Split FIRST, then substitute: splicing a path into the command string
    # before tokenizing breaks on spaces and quotes in the path.
    argv = shlex.split(cmd)
    if any("{input}" in arg for arg in argv):
        argv = [arg.replace("{input}", wav_path) for arg in argv]
    else:
        argv = argv + [wav_path]
    proc = subprocess.run(argv, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        sys.stderr.write(
            "parakeet failed (exit %d): %s\n" % (proc.returncode, proc.stderr.strip())
        )
        return None
    return proc.stdout.strip()


def transcribe(
    rec_path,
    script=None,
    script_text=None,
    transcript=None,
    parakeet_cmd=None,
    max_wer=0.25,
):
    expected = script_text
    if script:
        with open(script, "r", encoding="utf-8") as fh:
            expected = fh.read()
    heard = None
    if transcript:
        with open(transcript, "r", encoding="utf-8") as fh:
            heard = fh.read().strip()
    else:
        cmd = parakeet_command(parakeet_cmd)
        if cmd is None:
            print("parakeet: NOT-RUN")
            print(
                "  reason: no parakeet command found (looked at --parakeet-cmd,"
                " PARAKEET_CMD, PATH)"
            )
            print("  exact command once #834 transcription lane is available:")
            print(
                "    PARAKEET_CMD='parakeet transcribe {input}'"
                " python3 scripts/lab-score.py transcribe %s --script SCRIPT.txt" % rec_path
            )
            return 3
        print("parakeet_cmd=%s" % cmd)
        heard = run_parakeet(cmd, rec_path)
        if heard is None:
            return 2
    if expected is None:
        print("transcript: %s" % (heard or ""))
        print("no --script/--script-text given: transcript printed, nothing graded")
        return 0
    wer, sub, dele, ins, exp_n, heard_n = word_diff(expected, heard or "")
    print("transcript: %s" % (heard or ""))
    print("expected:   %s" % " ".join(normalize_words(expected)))
    print(
        "wer=%.3f substitutions=%d deletions=%d insertions=%d tokens=%d/%d"
        % (wer, sub, dele, ins, exp_n, heard_n)
    )
    verdict = "PASS" if wer <= max_wer else "FAIL"
    print("%s (max_wer=%.2f)" % (verdict, max_wer))
    return 0 if verdict == "PASS" else 1


# ------------------------------------------------------------------- selftest

def _am_noise(seconds=3.0, rate=8000, seed=5, mod_hz=13.0):
    """Deterministic amplitude-modulated noise: clearly audible, unrelated to speech."""
    rng = _Lcg(seed)
    return [
        0.25 * (2 * rng.random() - 1) * (0.5 + 0.5 * math.sin(2 * math.pi * mod_hz * i / rate))
        for i in range(int(seconds * rate))
    ]


def _score(src_path, rec_path):
    """(score, lag_ms) or (None, None)."""
    src_rate, src = read_wav(src_path)
    rec_rate, rec = read_wav(rec_path)
    src_env = envelope(src, src_rate)
    rec_env = envelope(rec, rec_rate)
    score, lag = best_lag(src_env, rec_env, 200, max(10, min(len(src_env), len(rec_env)) // 2))
    return score, (None if score is None else lag * 10)


def selftest():
    work = tempfile.mkdtemp(prefix="lab-score-selftest-")
    failures = []
    try:
        src = os.path.join(work, "source.wav")
        write_wav(src, generate_pattern(seconds=3.0, seed=7), 8000)

        # 1. identical: PASS at lag 0 with a near-perfect score.
        rc_ident = correlate(src, src)
        ident, ident_lag = _score(src, src)
        if rc_ident != 0 or ident < 0.99 or ident_lag != 0:
            failures.append("identical: expected PASS ~1.0 at lag 0, got %s@%s" % (ident, ident_lag))

        # 2. shifted: 1.5 s of leading silence + half gain + a little noise:
        #    PASS and the lag search must find the 1.5 s delay.
        rate, samples = read_wav(src)
        shift = int(1.5 * rate)
        shifted = [0.0] * shift + [0.5 * s for s in samples]
        shifted += [0.01 * math.sin(2 * math.pi * 300 * i / rate) for i in range(rate // 2)]
        shifted_path = os.path.join(work, "shifted.wav")
        write_wav(shifted_path, shifted, rate)
        rc_shift = correlate(src, shifted_path)
        shift_score, shift_lag = _score(src, shifted_path)
        if rc_shift != 0 or abs(shift_lag - 1500) > 20 or shift_score < 0.9:
            failures.append(
                "shifted: expected PASS at ~+1500 ms, got %s@%s ms" % (shift_score, shift_lag)
            )

        # 3. unrelated: audible AM noise must FAIL.
        unrelated = os.path.join(work, "unrelated.wav")
        write_wav(unrelated, _am_noise(), 8000)
        rc_unrel = correlate(src, unrelated)
        unrel_score, _ = _score(src, unrelated)
        if rc_unrel != 1:
            failures.append("unrelated: expected FAIL, got score %s" % (unrel_score,))

        if failures:
            print("selftest: FAIL (%s)" % "; ".join(failures))
            return 1
        print("selftest: PASS (identical PASS, shifted PASS, unrelated FAIL)")
        return 0
    finally:
        shutil.rmtree(work, ignore_errors=True)


# ----------------------------------------------------------------------- main

def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)

    gen = sub.add_parser("generate", help="write the deterministic test WAV")
    gen.add_argument("out")
    gen.add_argument("--seconds", type=float, default=3.0)
    gen.add_argument("--rate", type=int, default=8000)
    gen.add_argument("--seed", type=int, default=7)

    cor = sub.add_parser("correlate", help="envelope cross-correlation SRC vs REC")
    cor.add_argument("src")
    cor.add_argument("rec")
    cor.add_argument("--threshold", type=float, default=0.5)
    cor.add_argument("--max-lag", type=float, default=2.0, help="seconds, each side")
    cor.add_argument("--window-ms", type=int, default=10)

    tra = sub.add_parser("transcribe", help="Parakeet transcript diff (or NOT-RUN)")
    tra.add_argument("rec")
    tra.add_argument("--script", help="expected text file")
    tra.add_argument("--script-text", help="expected text inline")
    tra.add_argument("--transcript", help="grade an existing transcript file instead")
    tra.add_argument("--parakeet-cmd", help="command with {input} or argv append")
    tra.add_argument("--max-wer", type=float, default=0.25)

    sub.add_parser("selftest", help="synthetic WAV checks")

    args = parser.parse_args(argv)
    if args.command == "generate":
        write_wav(args.out, generate_pattern(args.seconds, args.rate, args.seed), args.rate)
        print(args.out)
        return 0
    if args.command == "correlate":
        return correlate(args.src, args.rec, args.threshold, args.max_lag, args.window_ms)
    if args.command == "transcribe":
        return transcribe(
            args.rec,
            script=args.script,
            script_text=args.script_text,
            transcript=args.transcript,
            parakeet_cmd=args.parakeet_cmd,
            max_wer=args.max_wer,
        )
    return selftest()


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
