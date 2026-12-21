#!/usr/bin/env python3
"""score_captions.py - turn captured caption events into proof numbers (WER + latencies).

Input schema (exact; the lead's test writes this) - events.json is a top-level JSON array:
  [ {"type": "partial|final", "text": "<caption string>", "t_ms": <number ms>, "stream": "<stream id>"}, ... ]
  type   : string, exactly "partial" or "final" (anything else is a hard error)
  text   : string caption text (may be empty)
  t_ms   : number, event timestamp in milliseconds (int or float)
  stream : string, stream/session id

Normalization pipeline (identical for reference and every caption, order fixed):
  1. lowercase            -> str.lower()
  2. strip punctuation    -> remove every char whose Unicode category starts with "P"
                             (apostrophes and hyphens are removed too: don't -> dont, well-known -> wellknown)
  3. collapse whitespace  -> tokenize on whitespace runs, join tokens with single spaces
  4. expand nothing       -> no contractions, no numbers->words, no expansions of any kind
WER: Levenshtein distance on normalized word lists (hyp vs reference), alignment backtrace
counts substitutions S, deletions D, insertions I; rate WER% = 100*(S+D+I)/len(ref_words).
Content word = normalized token not in STOPWORDS (documented list below).
First-two-content-words rule for "first CORRECT partial": take the reference's first two
content words in order (skipping stopwords), c1 c2; a partial is CORRECT iff its normalized
token list STARTS WITH [c1, c2] exactly at positions 0,1 in order.
Latency: latency_ms = event.t_ms - t0_ms, where t0_ms = --t0-ms = timestamp of the first fed
PCM chunk (capture start).
Pure stdlib Python 3.
"""
import argparse
import json
import sys
import unicodedata

STOPWORDS = frozenset("""
a an and are as at be but by for from has have he her his i in is it its of on or that the
their them then there these this to was were will with you your
""".split())


class ScoreError(Exception):
    pass


def normalize(text):
    """lowercase -> strip punctuation -> collapse whitespace -> token list."""
    if not isinstance(text, str):
        raise ScoreError("text must be a string, got %r" % (text,))
    s = text.lower()
    s = "".join(ch for ch in s if not unicodedata.category(ch).startswith("P"))
    toks = s.split()
    return toks


def lev_words(hyp, ref):
    """Levenshtein S/D/I counts on word lists. Returns (dist, S, D, I)."""
    n, m = len(hyp), len(ref)
    dp = [[0] * (m + 1) for _ in range(n + 1)]
    for i in range(1, n + 1):
        dp[i][0] = i
    for j in range(1, m + 1):
        dp[0][j] = j
    for i in range(1, n + 1):
        for j in range(1, m + 1):
            c = 0 if hyp[i - 1] == ref[j - 1] else 1
            dp[i][j] = min(dp[i - 1][j - 1] + c, dp[i - 1][j] + 1, dp[i][j - 1] + 1)
    # backtrace
    i, j = n, m
    s = d = ins = 0
    while i > 0 or j > 0:
        if i > 0 and j > 0 and dp[i][j] == dp[i - 1][j - 1] + (0 if hyp[i - 1] == ref[j - 1] else 1):
            if hyp[i - 1] != ref[j - 1]:
                s += 1
            i -= 1
            j -= 1
        elif i > 0 and dp[i][j] == dp[i - 1][j] + 1:
            ins += 1
            i -= 1
        else:
            d += 1
            j -= 1
    return s + d + ins, s, d, ins


def content_words(toks):
    return [t for t in toks if t not in STOPWORDS]


def main(argv=None):
    ap = argparse.ArgumentParser(prog="score_captions.py",
                                 description="WER + latency proof numbers for caption events.")
    ap.add_argument("events_json", help="JSON array of caption events (schema in module docstring)")
    ap.add_argument("--reference", required=True, help="reference transcript string")
    ap.add_argument("--t0-ms", type=float, default=0.0,
                    help="capture start: timestamp of the first fed PCM chunk, ms (default 0)")
    args = ap.parse_args(argv)

    try:
        with open(args.events_json, "r") as f:
            data = json.load(f)
    except OSError as e:
        raise ScoreError("cannot read events file: %s" % e)
    except json.JSONDecodeError as e:
        raise ScoreError("events file is not valid JSON: %s" % e)
    if not isinstance(data, list):
        raise ScoreError("events file must be a top-level JSON array of event objects")
    events = []
    for k, ev in enumerate(data):
        if not isinstance(ev, dict):
            raise ScoreError("event #%d is not an object" % k)
        for key in ("type", "text", "t_ms", "stream"):
            if key not in ev:
                raise ScoreError("event #%d missing required key %r" % (k, key))
        if ev["type"] not in ("partial", "final"):
            raise ScoreError("event #%d type %r not in {partial,final}" % (k, ev["type"]))
        if not isinstance(ev["text"], str):
            raise ScoreError("event #%d text not a string" % k)
        if not isinstance(ev["t_ms"], (int, float)) or isinstance(ev["t_ms"], bool):
            raise ScoreError("event #%d t_ms not a number" % k)
        if not isinstance(ev["stream"], str):
            raise ScoreError("event #%d stream not a string" % k)
        events.append(ev)

    ref_toks = normalize(args.reference)
    if not ref_toks:
        raise ScoreError("reference normalizes to zero words")
    n_ref = len(ref_toks)
    cw = content_words(ref_toks)
    if len(cw) < 2:
        raise ScoreError("reference has fewer than two content words (stopword list); cannot apply "
                         "first-two-content-words rule: content words = %r" % (cw,))
    c1, c2 = cw[0], cw[1]

    finals = [e for e in events if e["type"] == "final"]
    partials = [e for e in events if e["type"] == "partial"]
    if not finals:
        print("note: no final event in input")

    print("reference_normalized=%r" % (" ".join(ref_toks),))
    print("reference_words=%d stopwords_skipped=%d first_two_content_words=[%r, %r]"
          % (n_ref, len(ref_toks) - len(cw), c1, c2))
    print("t0_ms=%s" % args.t0_ms)
    print("")
    hdr = "%-4s %-7s %12s %10s %10s %6s %4s %4s %4s %s" % ("#", "type", "t_ms", "stream", "lat_ms", "wer%", "S", "D", "I", "normalized_text")
    print(hdr)
    print("-" * len(hdr))
    first_correct = None
    first_correct_idx = None
    final_idx = None
    for k, ev in enumerate(events):
        toks = normalize(ev["text"])
        dist, s, d, ins = lev_words(toks, ref_toks)
        wer = 100.0 * (dist) / n_ref
        lat = ev["t_ms"] - args.t0_ms
        txt = " ".join(toks)
        print("%-4d %-7s %12s %10s %10s %6.2f %4d %4d %4d %s"
              % (k, ev["type"], ev["t_ms"], ev["stream"][:10], round(lat, 3), wer, s, d, ins, txt[:60]))
        if ev["type"] == "partial" and first_correct is None:
            if len(toks) >= 2 and toks[0] == c1 and toks[1] == c2:
                first_correct = ev
                first_correct_idx = k
        if ev["type"] == "final" and final_idx is None:
            final_idx = k
    print("-" * len(hdr))
    # final caption WER
    if finals:
        fin = events[final_idx]
        ftoks = normalize(fin["text"])
        fdist, fs, fd, fi = lev_words(ftoks, ref_toks)
        final_wer = 100.0 * fdist / n_ref
        print("final_caption_event_index=%s t_ms=%s" % (final_idx, fin["t_ms"]))
        print("wer_final_words_S=%d D=%d I=%d dist=%d ref_words=%d wer_final_pct=%.4f"
              % (fs, fd, fi, fdist, n_ref, final_wer))
    else:
        print("wer_final_words_S=null D=null I=null dist=null ref_words=%d wer_final_pct=null (no final event)" % n_ref)
    if first_correct is not None:
        lat1 = first_correct["t_ms"] - args.t0_ms
        print("first_correct_partial_index=%s t_ms=%s latency_first_correct_partial_ms=%s words_chosen=[%r, %r]"
              % (first_correct_idx, first_correct["t_ms"], round(lat1, 3), c1, c2))
    else:
        print("first_correct_partial_index=null latency_first_correct_partial_ms=null words_chosen=[%r, %r] (no partial starts with them)"
              % (c1, c2))
    if finals:
        fin = events[final_idx]
        print("latency_final_ms=%s final_t_ms=%s" % (round(fin["t_ms"] - args.t0_ms, 3), fin["t_ms"]))
    else:
        print("latency_final_ms=null final_t_ms=null")
    print("partials_total=%d finals_total=%d" % (len(partials), len(finals)))
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except ScoreError as e:
        sys.stderr.write("error: %s\n" % e)
        sys.exit(1)
    except Exception as e:
        sys.stderr.write("error: unexpected %s: %s\n" % (type(e).__name__, e))
        sys.exit(1)
