#!/usr/bin/env python3
"""Pin gate for the Uri.decode parity oracle capture artifacts (#17).

The instrumented probe (app/src/androidTest/.../UriDecodeProbeTest.kt)
captures ground truth for android.net.Uri.decode into a TSV artifact.
Only PHYSICAL-device captures at the decision-rule API levels may be
pinned as expected values for the future pure decodeNumber; emulator
captures are provisional rehearsal data and must never validate.

This checker validates every committed artifact under
telecom-sim/src/test/resources/uri-decode-oracle/capture-*.tsv:
  1. SHA-256 sidecar (<file>.sha256) matches the artifact bytes.
  2. Provenance header carries sdk/release/manufacturer/model/hardware/
     fingerprint/date/appSha/vectors - all present, no placeholders.
  3. Emulator captures are rejected (fingerprint/hardware/model markers).
  4. Row set = the spec labels P1-P49 (P17a/P17b, P45a-d sublabels;
     P44b allowed as a documented superset), each exactly once,
     unknown/duplicate labels fail, header vectors= count matches.
  5. Per-row internal consistency: codepoint lists parse, UTF-16 lengths
     match the recorded char counts, and the escaped renderings unescape
     to exactly the codepoint-decoded strings. P43 (10^4 escapes) is
     validated by length+sha256 over the full decodedEsc payload.
  6. No probe-placeholder tokens (PROBE-DEPENDENT / DRIVER-NOTE) may leak
     into telecom-sim MAIN sources.

Usage: python3 scripts/check_uri_decode_oracle.py [ROOT]
Exit: 0 = PASS (including the pre-pin state: no artifacts committed),
      1 = VIOLATION(s).
"""

import argparse
import hashlib
import re
import sys
from pathlib import Path

ART_DIR = Path("telecom-sim/src/test/resources/uri-decode-oracle")
MAIN_SRC = Path("telecom-sim/src/main/kotlin")

SPEC_LABELS = (
    [f"P{i}" for i in range(1, 17)]
    + ["P17a", "P17b"]
    + [f"P{i}" for i in range(18, 45)]
    + ["P45a", "P45b", "P45c", "P45d"]
    + [f"P{i}" for i in range(46, 50)]
)
ALLOWED_EXTRA_LABELS = {"P44b"}

HEADER_FIELDS = (
    "sdk", "release", "manufacturer", "model", "hardware",
    "fingerprint", "date", "appSha", "vectors",
)
PLACEHOLDER_VALUES = {"", "UNKNOWN", "TODO", "TBD", "?", "NULL", "N/A", "NONE"}
EMULATOR_HARDWARE_SUBSTRINGS = (
    "goldfish", "ranchu", "cuttlefish", "emu64", "emulator", "vbox", "virtual",
)
EMULATOR_IDENT_SUBSTRINGS = (
    "sdk_gphone", "emulator", "emu64", "generic", "android_sdk",
)
# Decision rule: claude ruling (a) 2026-12-20 supersedes ORACLE2 §3.4's
# physical API 26/36 pairing. Pinnable captures are the physical lab
# handsets only: S20 at API 33 and S25 at API 37. The API 36 emulator
# capture is a comparison reference and stays non-pinnable (emulator
# rejection below), as are any API 26-28 emulator additions.
PINNABLE_SDK = {"33", "37"}
FORBIDDEN_MAIN_TOKENS = ("PROBE-DEPENDENT", "DRIVER-NOTE")

LABEL_RE = re.compile(r"^URI_DECODE_CAPTURE label=(\S+) (.*)$")
CP_RE = re.compile(r"U\+([0-9A-Fa-f]{4,6})")


def utf16_len_from_cps(cps):
    return sum(2 if cp > 0xFFFF else 1 for cp in cps)


def parse_cps_list(text):
    """'[U+0025,U+0041]' -> [0x25, 0x41]; None if malformed."""
    if not (text.startswith("[") and text.endswith("]")):
        return None
    inner = text[1:-1]
    if inner == "":
        return []
    parts = inner.split(",")
    cps = []
    for part in parts:
        m = CP_RE.fullmatch(part.strip())
        if not m:
            return None
        cp = int(m.group(1), 16)
        if cp > 0x10FFFF:
            return None
        cps.append(cp)
    return cps


def cps_to_str(cps):
    return "".join(chr(cp) for cp in cps)


def normalize_surrogates(s):
    """Combine valid UTF-16 surrogate pairs into single code points.

    The probe's escape() renders supplementary characters as two \\uXXXX
    UTF-16 units while codepoint lists carry one scalar; normalize both
    sides through UTF-16 so they compare equal (lone surrogates kept).
    """
    return s.encode("utf-16-le", "surrogatepass").decode("utf-16-le", "surrogatepass")


def esc_matches(esc, cps):
    if esc is None:
        return False
    un = unescape(esc)
    if un is None:
        return False
    return normalize_surrogates(un) == normalize_surrogates(cps_to_str(cps))


ROW_KEYS = (
    "inputChars", "inputCps", "inputEsc", "result", "decodedChars",
    "decodedCps", "decodedEsc", "exceptionClass", "exceptionMessageChars",
    "exceptionMessageCps", "exceptionMessageEsc",
)


def count_field(rest, key):
    return len(re.findall(r"(?:^| )" + re.escape(key) + r"=", rest))


def unescape(s):
    out = []
    i = 0
    while i < len(s):
        c = s[i]
        if c != "\\":
            out.append(c)
            i += 1
            continue
        if i + 1 >= len(s):
            return None
        nxt = s[i + 1]
        if nxt == "\\":
            out.append("\\")
            i += 2
        elif nxt == "n":
            out.append("\n")
            i += 2
        elif nxt == "r":
            out.append("\r")
            i += 2
        elif nxt == "t":
            out.append("\t")
            i += 2
        elif nxt == "u":
            hexpart = s[i + 2:i + 6]
            if len(hexpart) != 4 or not all(ch in "0123456789abcdefABCDEF" for ch in hexpart):
                return None
            out.append(chr(int(hexpart, 16)))
            i += 6
        else:
            return None
    return "".join(out)


def field_value(rest, key):
    """Value of `key=` up to the next known key boundary or end."""
    m = re.search(r"(?:^| )" + re.escape(key) + r"=", rest)
    if not m:
        return None
    start = m.end()
    # Keys that follow in probe rows; esc-typed values run to the next key.
    nxt = re.search(
        r" (result|inputChars|inputSha256|inputCps|inputEsc|decodedChars|"
        r"decodedCps|decodedEsc|exceptionClass|exceptionMessageChars|"
        r"exceptionMessageCps|exceptionMessageEsc)=", rest[start:])
    end = start + nxt.start() if nxt else len(rest)
    return rest[start:end]


def check_header(line, rel, out):
    if not line.startswith("# URI_DECODE_CAPTURE_PROVENANCE"):
        out.append(f"{rel}: missing provenance header")
        return
    fields = {}
    for key in HEADER_FIELDS:
        if len(re.findall(r"(?:^| )" + re.escape(key) + r"=", line)) > 1:
            out.append(f"{rel}: provenance duplicate field {key!r}")
        m = re.search(r"(?:^| )" + key + r"=(\S+)", line)
        fields[key] = m.group(1) if m else None
    for key, val in fields.items():
        if val is None:
            out.append(f"{rel}: provenance missing field {key!r}")
        elif (
            val.upper() in PLACEHOLDER_VALUES
            or val.upper().startswith("UNKNOWN")
            or (val.startswith("<") and val.endswith(">"))
        ):
            out.append(f"{rel}: provenance placeholder field {key}={val!r}")
    sdk = fields.get("sdk")
    if sdk and sdk not in PINNABLE_SDK:
        out.append(
            f"{rel}: provenance sdk={sdk!r} not pinnable (decision rule: "
            f"physical API {sorted(PINNABLE_SDK)} only)"
        )
    app_sha = fields.get("appSha")
    if app_sha and not re.fullmatch(r"[0-9a-f]{40}", app_sha):
        out.append(f"{rel}: provenance appSha is not a 40-hex git SHA: {app_sha!r}")
    hardware = (fields.get("hardware") or "").lower()
    ident = " ".join(
        (fields.get(k) or "") for k in ("fingerprint", "model", "hardware")
    ).lower()
    if (
        any(s in hardware for s in EMULATOR_HARDWARE_SUBSTRINGS)
        or any(s in ident for s in EMULATOR_IDENT_SUBSTRINGS)
    ):
        out.append(
            f"{rel}: emulator capture is provisional and must not be pinned "
            f"(hardware={hardware!r})"
        )
    return fields


def check_input_side(label, rest, rel, out, exception=False):
    """Validate inputChars/inputCps/inputEsc consistency (full or P43-form)."""
    input_chars_raw = field_value(rest, "inputChars")
    if input_chars_raw is None:
        out.append(f"{rel}:{label}: missing inputChars")
        return
    try:
        input_chars = int(input_chars_raw)
    except ValueError:
        out.append(f"{rel}:{label}: non-integer inputChars")
        return
    if label == "P43":
        check_p43_input(rest, rel, input_chars, out, exception=exception)
        return
    input_cps_raw = field_value(rest, "inputCps")
    input_esc = field_value(rest, "inputEsc")
    if input_cps_raw is None or input_esc is None:
        out.append(f"{rel}:{label}: missing inputCps/inputEsc")
        return
    input_cps = parse_cps_list(input_cps_raw.strip())
    if input_cps is None:
        out.append(f"{rel}:{label}: malformed inputCps")
        return
    if utf16_len_from_cps(input_cps) != input_chars:
        out.append(f"{rel}:{label}: inputChars mismatch with inputCps")
    if not esc_matches(input_esc, input_cps):
        out.append(f"{rel}:{label}: inputEsc does not unescape to inputCps")


def check_p43_input(rest, rel, input_chars, out, exception=False):
    # Probe format: head inputSha256 always; trailing copy only on OK path.
    # Whole-token 64-hex required (suffix junk must not prefix-match).
    tokens = re.findall(r"inputSha256=(\S+)", rest)
    expected = 1 if exception else 2
    if (
        len(tokens) != expected
        or any(not re.fullmatch(r"[0-9a-f]{64}", t) for t in tokens)
        or len(set(tokens)) != 1
    ):
        out.append(
            f"{rel}:P43: inputSha256 must appear {expected}x "
            f"({'exception' if exception else 'head+tail'}), equal, 64-hex"
        )
    expected_input = "%41" * 10_000
    if tokens and tokens[0] != hashlib.sha256(
        expected_input.encode("utf-8", "surrogatepass")
    ).hexdigest():
        out.append(f"{rel}:P43: inputSha256 does not match probe input")
    if input_chars != 30_000:
        out.append(f"{rel}:P43: inputChars must be 30000 for probe input")
    cps_raw = field_value(rest, "inputCps") or ""
    len_m = re.search(r"\[len=(\d+)\s", cps_raw)
    if not len_m or int(len_m.group(1)) != input_chars:
        out.append(f"{rel}:P43: inputCps len mismatch with inputChars")
    exp_cps = [ord(ch) for ch in expected_input]
    for part, exp in (("head", exp_cps[:32]), ("tail", exp_cps[-32:])):
        m = re.search(part + r"=\[([^\]]*)\]", cps_raw)
        got = parse_cps_list("[" + m.group(1) + "]") if m else None
        if got != exp:
            out.append(f"{rel}:P43: inputCps {part} does not match probe input")
    esc = field_value(rest, "inputEsc") or ""
    if not (esc.startswith("<head32:") and " tail32:" in esc and esc.endswith(">")):
        out.append(f"{rel}:P43: inputEsc not in head32/tail32 truncated form")
    else:
        head_esc = esc[len("<head32:"):esc.index(" tail32:")]
        tail_esc = esc[esc.index(" tail32:") + len(" tail32:"):-1]
        if unescape(head_esc) != expected_input[:32] or \
                unescape(tail_esc) != expected_input[-32:]:
            out.append(f"{rel}:P43: inputEsc content does not match probe input")


def check_row(label, rest, rel, out, header_fields=None):
    result = field_value(rest, "result")
    if result not in ("OK", "EXCEPTION"):
        out.append(f"{rel}:{label}: missing/invalid result={result!r}")
        return
    # Row provenance must agree with the header (first sdk/hardware in row).
    if header_fields:
        for key in ("sdk", "hardware"):
            if len(re.findall(r"(?:^| )" + key + r"=", rest)) > 1:
                out.append(f"{rel}:{label}: duplicate row field {key!r}")
        for key in ("sdk", "hardware"):
            m = re.search(r"(?:^| )" + key + r"=(\S+)", rest)
            if m and header_fields.get(key) and m.group(1) != header_fields[key]:
                out.append(
                    f"{rel}:{label}: row {key}={m.group(1)!r} != "
                    f"header {key}={header_fields[key]!r}"
                )
    # Duplicate-field shadowing guard: each key at most once (inputSha256
    # is handled separately: exactly twice-equal on P43, absent otherwise
    # is tolerated only via check_p43_input on that label).
    for key in ROW_KEYS:
        if count_field(rest, key) > 1:
            out.append(f"{rel}:{label}: duplicate field {key!r}")
    if label != "P43" and count_field(rest, "inputSha256") > 0:
        # Non-P43 rows carry no inputSha256 in probe format; two or more
        # occurrences are shadowing, one is tolerated only if 64-hex.
        shas = re.findall(r"inputSha256=(\S+)", rest)
        if len(shas) > 1 or (shas and not re.fullmatch(r"[0-9a-f]{64}", shas[0])):
            out.append(f"{rel}:{label}: ambiguous inputSha256 field")
    if result == "EXCEPTION":
        exc = field_value(rest, "exceptionClass")
        if not exc or not re.fullmatch(r"[\w.$]+", exc):
            out.append(f"{rel}:{label}: EXCEPTION row without exceptionClass")
        check_input_side(label, rest, rel, out, exception=True)
        msg_chars_raw = field_value(rest, "exceptionMessageChars")
        msg_cps_raw = field_value(rest, "exceptionMessageCps")
        msg_esc = field_value(rest, "exceptionMessageEsc")
        if msg_chars_raw is None or msg_cps_raw is None or msg_esc is None:
            out.append(f"{rel}:{label}: EXCEPTION row missing message fields")
            return
        try:
            msg_chars = int(msg_chars_raw)
        except ValueError:
            out.append(f"{rel}:{label}: non-integer exceptionMessageChars")
            return
        msg_cps = parse_cps_list(msg_cps_raw.strip())
        if msg_cps is None:
            out.append(f"{rel}:{label}: malformed exceptionMessageCps")
            return
        if utf16_len_from_cps(msg_cps) != msg_chars:
            out.append(f"{rel}:{label}: exceptionMessageChars mismatch")
        if not esc_matches(msg_esc, msg_cps):
            out.append(f"{rel}:{label}: exceptionMessageEsc mismatch")
        return
    # OK rows.
    decoded_chars_raw = field_value(rest, "decodedChars")
    if decoded_chars_raw is None:
        out.append(f"{rel}:{label}: OK row missing decodedChars")
        return
    try:
        decoded_chars = int(decoded_chars_raw)
    except ValueError:
        out.append(f"{rel}:{label}: non-integer decodedChars")
        return
    check_input_side(label, rest, rel, out)
    decoded_esc = field_value(rest, "decodedEsc")
    if label == "P43":
        check_p43(rest, rel, decoded_chars, decoded_esc, out)
        return
    decoded_cps_raw = field_value(rest, "decodedCps")
    if decoded_cps_raw is None or decoded_esc is None:
        out.append(f"{rel}:{label}: OK row missing decoded codepoint/escape fields")
        return
    decoded_cps = parse_cps_list(decoded_cps_raw.strip())
    if decoded_cps is None:
        out.append(f"{rel}:{label}: malformed decodedCps")
        return
    if utf16_len_from_cps(decoded_cps) != decoded_chars:
        out.append(f"{rel}:{label}: decodedChars mismatch with decodedCps")
    # decodedEsc may be followed by " inputSha256=..." only on P43 (handled
    # above); for normal rows it runs to end of line.
    if not esc_matches(decoded_esc, decoded_cps):
        out.append(f"{rel}:{label}: decodedEsc does not unescape to decodedCps")


def check_p43(rest, rel, decoded_chars, decoded_esc, out):
    decoded_cps_raw = field_value(rest, "decodedCps") or ""
    sha_m = re.search(r"sha256=(\S+)", decoded_cps_raw)
    if sha_m and not re.fullmatch(r"[0-9a-f]{64}", sha_m.group(1)):
        sha_m = None
    len_m = re.search(r"len=(\d+)\s", decoded_cps_raw)
    if not sha_m or not len_m:
        out.append(f"{rel}:P43: truncated decodedCps missing len/sha256")
        return
    if decoded_esc is None:
        out.append(f"{rel}:P43: missing decodedEsc")
        return
    # decodedEsc runs to the trailing " inputSha256=" (field_value already
    # stops decodedEsc there); read the input hash as its own field.
    esc = decoded_esc
    input_sha = field_value(rest, "inputSha256")
    decoded = unescape(esc)
    if decoded is None:
        out.append(f"{rel}:P43: decodedEsc does not unescape")
        return
    if utf16_len_from_cps([ord(ch) for ch in decoded]) != decoded_chars:
        out.append(f"{rel}:P43: decodedChars mismatch with decodedEsc")
    digest = hashlib.sha256(decoded.encode("utf-8", "surrogatepass")).hexdigest()
    if digest != sha_m.group(1):
        out.append(f"{rel}:P43: decoded sha256 mismatch with decodedEsc")
    if int(len_m.group(1)) != decoded_chars:
        out.append(f"{rel}:P43: decodedCps len mismatch with decodedChars")
    # Decoded head/tail codepoint lists must match decodedEsc content
    # (first/last 32 UTF-16 units, mirroring probe take/takeLast semantics).
    raw16 = decoded.encode("utf-16-le", "surrogatepass")
    units = [int.from_bytes(raw16[i:i + 2], "little") for i in range(0, len(raw16), 2)]
    for part, exp in (("head", units[:32]), ("tail", units[-32:])):
        m = re.search(part + r"=\[([^\]]*)\]", decoded_cps_raw)
        got = parse_cps_list("[" + m.group(1) + "]") if m else None
        if got != exp:
            out.append(f"{rel}:P43: decodedCps {part} does not match decodedEsc")
    if input_sha is None:
        out.append(f"{rel}:P43: missing inputSha256")


def check_artifact(path, rel, out):
    data = path.read_bytes()
    sidecar = path.with_suffix(path.suffix + ".sha256")
    if not sidecar.is_file():
        out.append(f"{rel}: missing sha256 sidecar {sidecar.name}")
    else:
        token = sidecar.read_text(encoding="utf-8", errors="replace").split()
        digest = hashlib.sha256(data).hexdigest()
        if not token or token[0] != digest:
            out.append(f"{rel}: sha256 sidecar mismatch")
    text = data.decode("utf-8", "surrogateescape")
    lines = text.splitlines()
    if not lines:
        out.append(f"{rel}: empty artifact")
        return
    fields = check_header(lines[0], rel, out) or {}
    rows = {}
    dupes = []
    for line in lines[1:]:
        if not line.strip():
            continue
        m = LABEL_RE.match(line)
        if not m:
            out.append(f"{rel}: unparseable row: {line[:80]!r}")
            continue
        label, rest = m.group(1), m.group(2)
        if label in rows:
            dupes.append(label)
        rows[label] = rest
    for label in dupes:
        out.append(f"{rel}:{label}: duplicate row")
    allowed = set(SPEC_LABELS) | ALLOWED_EXTRA_LABELS
    for label in SPEC_LABELS:
        if label not in rows:
            out.append(f"{rel}:{label}: missing spec row")
    for label in rows:
        if label not in allowed:
            out.append(f"{rel}:{label}: unknown label")
    vectors_raw = fields.get("vectors")
    if vectors_raw is not None:
        try:
            if int(vectors_raw) != len(rows):
                out.append(f"{rel}: header vectors={vectors_raw} != row count {len(rows)}")
        except ValueError:
            out.append(f"{rel}: header vectors not an integer: {vectors_raw!r}")
    for label, rest in rows.items():
        check_row(label, rest, rel, out, header_fields=fields)


def problems(root):
    """Return a list of gate violations for the tree at root."""
    root = Path(root)
    out = []
    art_dir = root / ART_DIR
    artifacts = sorted(art_dir.glob("capture-*.tsv")) if art_dir.is_dir() else []
    if art_dir.is_dir() and not artifacts:
        out.append(f"{ART_DIR}: directory exists but holds no capture-*.tsv artifact")
    for path in artifacts:
        check_artifact(path, str(path.relative_to(root)), out)
    main_src = root / MAIN_SRC
    if main_src.is_dir():
        sources = sorted(main_src.rglob("*.kt")) + sorted(main_src.rglob("*.java"))
        for src in sources:
            text = src.read_text(encoding="utf-8", errors="replace").upper()
            for token in FORBIDDEN_MAIN_TOKENS:
                if token in text:
                    rel = src.relative_to(root)
                    out.append(f"{rel}: probe placeholder token {token!r} in main sources")
    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("root", nargs="?", default=".", metavar="ROOT")
    args = ap.parse_args(argv)
    found = problems(args.root)
    for line in found:
        print(line)
    artifacts = sorted((Path(args.root) / ART_DIR).glob("capture-*.tsv")) \
        if (Path(args.root) / ART_DIR).is_dir() else []
    if not artifacts:
        print("uri-decode-oracle: no capture artifacts committed (pre-pin)")
    print(f"uri-decode-oracle: {len(found)} violation(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
