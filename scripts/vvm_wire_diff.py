#!/usr/bin/env python3
"""Compares what the app and the mailbox said to each other in two EsVoicemail logs (#1471).

    vvm_wire_diff.py REAL.log FAKE.log

Both come from `adb logcat -d -s EsVoicemail` of a debug build: one against the real service, one
against vvm_fake_telus.py. Message numbers, counts and times are levelled out; what remains is the
order and wording of every step. Prints the steps only one side has; exit code 1 if there are any.
"""
import difflib
import re
import sys


def steps(path):
    out = []
    for line in open(path, errors="replace"):
        found = re.search(r"EsVoicemail\s*(?:\(\s*\d+\))?: (.*)", line)
        if not found or "adbd" in line:
            continue
        s = re.sub(r"wire \+\d+ms", "wire", found[1].rstrip())
        s = re.sub(r"\b([AT])\d+\b", r"\1#", s)
        s = re.sub(r"vvmv(west|east)", "vvmv*", s)
        s = re.sub(r"(afterRequest|bytes|secs|uid|chars|sub|id|c|l|ipt)=?\s?\d+(ms)?", r"\1=#", s)
        s = re.sub(r"\d+", "#", s)
        # A list of messages counts once: the two mailboxes hold different ones.
        if not out or out[-1] != s:
            out.append(s)
    return out


def main():
    real, fake = (steps(p) for p in sys.argv[1:3])
    kinds_real, kinds_fake = set(real), set(fake)
    lines = list(difflib.unified_diff(real, fake, "real", "fake", lineterm="", n=1))
    print("\n".join(lines[:200]))
    print(f"\nonly real ({len(kinds_real - kinds_fake)}):", *sorted(kinds_real - kinds_fake), sep="\n  ")
    print(f"\nonly fake ({len(kinds_fake - kinds_real)}):", *sorted(kinds_fake - kinds_real), sep="\n  ")
    sys.exit(bool(kinds_real ^ kinds_fake))


if __name__ == "__main__":
    main()
