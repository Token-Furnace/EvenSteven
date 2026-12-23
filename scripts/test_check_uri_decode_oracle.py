"""Tests for check_uri_decode_oracle.py (#17 oracle pin gate).

Hermetic: synthetic capture artifacts (probe-format rows) are generated in
tempfile trees and mutated only there. No device data is committed; the
emulator rehearsal artifact must FAIL this gate (provisional, unpinnable).
"""

import hashlib
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
sys.path.insert(0, str(HERE))
import check_uri_decode_oracle as core  # noqa: E402

ART_REL = "telecom-sim/src/test/resources/uri-decode-oracle"
MAIN_REL = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom"
APP_SHA = "0123456789abcdef0123456789abcdef01234567"
PROV = (
    "sdk=33 release=13 manufacturer=Google model=Pixel_8 hardware=husky "
    "fingerprint=google/husky/pixel:13/ABC/123:userdebug/dev-keys "
    "date=2026-01-01T00:00:00Z appSha=" + APP_SHA
)

# Probe inputs (ORACLE2 section 2), decoded values synthetic-but-format-true.
INPUTS = {
    "P1": "%20", "P2": "%40", "P3": "%2B", "P4": "%23", "P5": "%2A",
    "P6": "%2C", "P7": "%3B", "P8": "%25", "P9": "%2b",
    "P10": "%E2%82%AC", "P11": "%C3%A9", "P12": "%2", "P13": "%GG",
    "P14": "555%", "P15": "%zz", "P16": "+", "P17a": "+49 89 123456",
    "P17b": "Café", "P18": "", "P19": "%2B44%2G%20", "P20": "%u20AC",
    "P21": "%FF", "P22": "%C3%28", "P23": "%00", "P24": "%0A",
    "P25": "%0D", "P26": "%09", "P27": "%7F", "P28": "%C2%80",
    "P29": "%E2%82", "P30": "%FF%FF", "P31": "%E2%82%28", "P32": "%C0%80",
    "P33": "%ED%A0%80", "P34": "%F4%90%80%80", "P35": "%F0%9F%98%80",
    "P36": "\U0001F600", "P37": "%2520", "P38": "%%2B", "P39": "%G2",
    "P40": "%2G", "P41": "%aF", "P42": "%31", "P43": "%41" * 10_000,
    "P44": "\ud800", "P44b": "\ud800A",
    "P45a": " 5551234", "P45b": "5551234 ", "P45c": " 5551234 ",
    "P45d": "%205551234%20", "P46": "%E2%80%AE", "P47": "%31%31%32",
    "P48": "\\n", "P49": "A\\%0A",
}
DECODED = {
    "P3": "+", "P16": "+", "P21": "\ufffd", "P23": "\x00",
    "P37": "%20", "P43": "A" * 10_000, "P47": "112",
}


def cps_str(s):
    return ",".join("U+%04X" % ord(ch) for ch in s)


def utf16_len(s):
    return sum(2 if ord(ch) > 0xFFFF else 1 for ch in s)


def escape(s):
    # Mirror the probe: iterate UTF-16 code units (supplementary chars are
    # escaped per surrogate unit, e.g. U+1F600 -> \uD83D\uDE00).
    raw = s.encode("utf-16-le", "surrogatepass")
    units = [int.from_bytes(raw[i:i + 2], "little") for i in range(0, len(raw), 2)]
    out = []
    for o in units:
        ch = chr(o)
        if ch == "\\":
            out.append("\\\\")
        elif ch == "\n":
            out.append("\\n")
        elif ch == "\r":
            out.append("\\r")
        elif ch == "\t":
            out.append("\\t")
        elif o < 0x20 or 0x7F <= o <= 0x9F or 0xD800 <= o <= 0xDFFF:
            out.append("\\u%04X" % o)
        else:
            out.append(ch)
    return "".join(out)


def sha256_hex(s):
    return hashlib.sha256(s.encode("utf-8", "surrogatepass")).hexdigest()


def make_row(label, prov=PROV, exception=None, tamper=None):
    inp = INPUTS[label]
    if exception:
        return (
            f"URI_DECODE_CAPTURE label={label} {prov} inputChars={utf16_len(inp)} "
            f"inputCps=[{cps_str(inp)}] inputEsc={escape(inp)} result=EXCEPTION "
            f"exceptionClass={exception} exceptionMessageChars=4 "
            f"exceptionMessageCps=[U+0062,U+006F,U+006F,U+006D] exceptionMessageEsc=boom"
        )
    dec = DECODED.get(label, inp)
    if label == "P43":
        head_cps = cps_str(inp[:32])
        tail_cps = cps_str(inp[-32:])
        dhead = cps_str(dec[:32])
        dtail = cps_str(dec[-32:])
        row = (
            f"URI_DECODE_CAPTURE label={label} {prov} "
            f"inputChars={utf16_len(inp)} inputSha256={sha256_hex(inp)} "
            f"inputCps=[len={utf16_len(inp)} head=[{head_cps}] tail=[{tail_cps}]] "
            f"inputEsc=<head32:{escape(inp[:32])} tail32:{escape(inp[-32:])}> "
            f"result=OK decodedChars={utf16_len(dec)} "
            f"decodedCps=[len={utf16_len(dec)} sha256={sha256_hex(dec)} "
            f"head=[{dhead}] tail=[{dtail}]] DRIVER-NOTE-FULL-LIST-OMITTED-BY-DESIGN "
            f"decodedEsc={escape(dec)} inputSha256={sha256_hex(inp)}"
        )
    else:
        row = (
            f"URI_DECODE_CAPTURE label={label} {prov} inputChars={utf16_len(inp)} "
            f"inputCps=[{cps_str(inp)}] inputEsc={escape(inp)} "
            f"result=OK decodedChars={utf16_len(dec)} "
            f"decodedCps=[{cps_str(dec)}] decodedEsc={escape(dec)}"
        )
    if tamper:
        row = tamper(row)
    return row


def build_artifact(rows=None, prov=PROV, vectors=None, sidecar=True, bad_sidecar=False):
    if rows is None:
        rows = [make_row(label) for label in sorted(INPUTS, key=lambda l: (len(l), l))]
    n = len(rows) if vectors is None else vectors
    header = f"# URI_DECODE_CAPTURE_PROVENANCE {prov} vectors={n}"
    text = "\n".join([header] + rows) + "\n"
    data = text.encode("utf-8", "surrogateescape")
    digest = hashlib.sha256(data).hexdigest()
    if bad_sidecar:
        digest = "0" * 64
    return data, (digest + "\n").encode() if sidecar else None


class UriDecodeOracleGate(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        (self.root / MAIN_REL).mkdir(parents=True)
        self.art_dir = self.root / ART_REL
        self.art_dir.mkdir(parents=True)

    def tearDown(self):
        self.tmp.cleanup()

    def write_artifact(self, data, sidecar, name="capture-physical.tsv"):
        (self.art_dir / name).write_bytes(data)
        if sidecar is not None:
            (self.art_dir / (name + ".sha256")).write_bytes(sidecar)

    def problems(self):
        return core.problems(self.root)

    def assert_problem(self, needle):
        found = self.problems()
        self.assertTrue(
            any(needle in p for p in found),
            f"expected problem containing {needle!r}; got {found}",
        )

    def test_happy_path_physical_artifact_passes(self):
        data, sidecar = build_artifact()
        self.write_artifact(data, sidecar)
        self.assertEqual([], self.problems())

    def test_no_artifacts_pre_pin_passes(self):
        shutil.rmtree(self.art_dir)
        self.assertEqual([], self.problems())

    def test_empty_dir_fails(self):
        self.assert_problem("holds no capture")

    def test_sidecar_mismatch_fails(self):
        data, sidecar = build_artifact(bad_sidecar=True)
        self.write_artifact(data, sidecar)
        self.assert_problem("sha256 sidecar mismatch")

    def test_missing_sidecar_fails(self):
        data, _ = build_artifact(sidecar=False)
        self.write_artifact(data, None)
        self.assert_problem("missing sha256 sidecar")

    def test_missing_appsha_fails(self):
        prov = PROV.replace(f" appSha={APP_SHA}", "")
        data, sidecar = build_artifact(prov=prov)
        self.write_artifact(data, sidecar)
        self.assert_problem("missing field 'appSha'")

    def test_placeholder_manufacturer_fails(self):
        prov = PROV.replace("manufacturer=Google", "manufacturer=UNKNOWN")
        data, sidecar = build_artifact(prov=prov)
        self.write_artifact(data, sidecar)
        self.assert_problem("placeholder field manufacturer")

    def test_emulator_fingerprint_rejected(self):
        prov = PROV.replace(
            "fingerprint=google/husky/pixel:13/ABC/123:userdebug/dev-keys",
            "fingerprint=google/sdk_gphone64_x86_64/emu64xa:16/BE2A/123:userdebug/dev-keys",
        )
        data, sidecar = build_artifact(prov=prov)
        self.write_artifact(data, sidecar)
        self.assert_problem("emulator capture is provisional")

    def test_missing_label_fails(self):
        rows = [make_row(l) for l in sorted(INPUTS) if l != "P37"]
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("P37: missing spec row")

    def test_duplicate_label_fails(self):
        rows = [make_row(l) for l in sorted(INPUTS)] + [make_row("P3")]
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("P3: duplicate row")

    def test_unknown_label_fails(self):
        rows = [make_row(l) for l in sorted(INPUTS)]
        fake = make_row("P3").replace("label=P3", "label=P99", 1)
        data, sidecar = build_artifact(rows=rows + [fake])
        self.write_artifact(data, sidecar)
        self.assert_problem("P99: unknown label")

    def test_vectors_count_mismatch_fails(self):
        data, sidecar = build_artifact(vectors=999)
        self.write_artifact(data, sidecar)
        self.assert_problem("header vectors=999")

    def test_decoded_chars_tamper_fails(self):
        rows = []
        for label in sorted(INPUTS):
            if label == "P3":
                rows.append(make_row(label, tamper=lambda r: r.replace(
                    "decodedChars=1", "decodedChars=7", 1)))
            else:
                rows.append(make_row(label))
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("P3: decodedChars mismatch")

    def test_p43_hash_tamper_fails(self):
        rows = []
        for label in sorted(INPUTS):
            if label == "P43":
                rows.append(make_row(label, tamper=lambda r: r.replace(
                    "decodedEsc=" + "A" * 10_000, "decodedEsc=" + "B" * 10_000, 1)))
            else:
                rows.append(make_row(label))
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("P43: decoded sha256 mismatch")

    def test_exception_row_accepted(self):
        rows = []
        for label in sorted(INPUTS):
            if label == "P21":
                rows.append(make_row(label, exception="java.lang.IllegalStateException"))
            else:
                rows.append(make_row(label))
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assertEqual([], self.problems())

    def test_real_tree_passes_pre_pin(self):
        # Real-tree gate (CI discover runs this): pre-pin there are no
        # committed artifacts, so the gate must pass on the actual repo.
        self.assertEqual([], core.problems(ROOT))

    def test_sdk_not_pinnable_fails(self):
        prov = PROV.replace("sdk=33", "sdk=35")
        data, sidecar = build_artifact(prov=prov)
        self.write_artifact(data, sidecar)
        self.assert_problem("not pinnable")

    def test_p43_input_tamper_fails(self):
        rows = []
        for label in sorted(INPUTS):
            if label == "P43":
                rows.append(make_row(label, tamper=lambda r: r.replace(
                    "inputChars=" + str(utf16_len(INPUTS["P43"])), "inputChars=999", 1)))
            else:
                rows.append(make_row(label))
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("P43: inputCps len mismatch")

    def test_exception_row_tamper_fails(self):
        rows = []
        for label in sorted(INPUTS):
            if label == "P3":
                rows.append(make_row(label, exception="java.lang.RuntimeException",
                                     tamper=None).replace(
                    "exceptionMessageChars=4", "exceptionMessageChars=99", 1))
            else:
                rows.append(make_row(label))
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("P3: exceptionMessageChars mismatch")

    def test_emulator_hardware_variant_fails(self):
        prov = PROV.replace("hardware=husky", "hardware=goldfish64")
        data, sidecar = build_artifact(prov=prov)
        self.write_artifact(data, sidecar)
        self.assert_problem("emulator capture is provisional")

    def test_missing_input_esc_fails_without_crash(self):
        rows = []
        for label in sorted(INPUTS):
            if label == "P3":
                rows.append(make_row(label, tamper=lambda r: r.replace(
                    " inputEsc=%2B", "", 1)))
            else:
                rows.append(make_row(label))
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("P3: missing inputCps/inputEsc")

    def test_out_of_range_codepoint_fails_without_crash(self):
        rows = []
        for label in sorted(INPUTS):
            if label == "P3":
                rows.append(make_row(label, tamper=lambda r: r.replace(
                    "decodedCps=[U+002B]", "decodedCps=[U+110000]", 1)))
            else:
                rows.append(make_row(label))
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("P3: malformed decodedCps")

    def test_duplicate_field_fails(self):
        rows = []
        for label in sorted(INPUTS):
            if label == "P3":
                rows.append(make_row(label, tamper=lambda r: r.replace(
                    "decodedEsc=+", "decodedEsc=+ decodedEsc=GARBAGE", 1)))
            else:
                rows.append(make_row(label))
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("P3: duplicate field 'decodedEsc'")

    def test_p43_exception_row_passes(self):
        # Probe exception path emits ONE inputSha256 (head only). Build a
        # probe-format P43 EXCEPTION row manually (truncated input fields).
        inp = INPUTS["P43"]
        head_cps = cps_str(inp[:32])
        tail_cps = cps_str(inp[-32:])
        exc_row = (
            f"URI_DECODE_CAPTURE label=P43 {PROV} inputChars={utf16_len(inp)} "
            f"inputSha256={sha256_hex(inp)} "
            f"inputCps=[len={utf16_len(inp)} head=[{head_cps}] tail=[{tail_cps}]] "
            f"inputEsc=<head32:{escape(inp[:32])} tail32:{escape(inp[-32:])}> "
            f"result=EXCEPTION exceptionClass=java.lang.RuntimeException "
            f"exceptionMessageChars=4 "
            f"exceptionMessageCps=[U+0062,U+006F,U+006F,U+006D] exceptionMessageEsc=boom"
        )
        rows = [exc_row if l == "P43" else make_row(l) for l in sorted(INPUTS)]
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assertEqual([], self.problems())

    def test_header_duplicate_sdk_fails(self):
        data, sidecar = build_artifact(prov=PROV + " sdk=99")
        self.write_artifact(data, sidecar)
        self.assert_problem("provenance duplicate field 'sdk'")

    def test_row_sdk_mismatch_fails(self):
        rows = []
        for label in sorted(INPUTS):
            if label == "P3":
                rows.append(make_row(label, tamper=lambda r: r.replace(
                    "sdk=33", "sdk=99", 1)))
            else:
                rows.append(make_row(label))
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("row sdk='99' != header")

    def test_p43_wrong_head_cps_fails(self):
        rows = []
        for label in sorted(INPUTS):
            if label == "P43":
                rows.append(make_row(label, tamper=lambda r: r.replace(
                    "head=[U+0025", "head=[U+0041", 1)))
            else:
                rows.append(make_row(label))
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("P43: inputCps head does not match probe input")

    def test_p43_65hex_sha_fails(self):
        rows = []
        for label in sorted(INPUTS):
            if label == "P43":
                good = sha256_hex(INPUTS["P43"])
                rows.append(make_row(label, tamper=lambda r: r.replace(
                    "inputSha256=" + good, "inputSha256=" + good + "a", 1)))
            else:
                rows.append(make_row(label))
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("P43: inputSha256 must appear")

    def test_p43_decoded_head_garbage_fails(self):
        rows = []
        for label in sorted(INPUTS):
            if label == "P43":
                rows.append(make_row(label, tamper=lambda r: r.replace(
                    "head=[U+0041", "head=[U+0042", 1)))
            else:
                rows.append(make_row(label))
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("P43: decodedCps head does not match decodedEsc")

    def test_row_second_sdk_fails(self):
        rows = []
        for label in sorted(INPUTS):
            if label == "P3":
                rows.append(make_row(label, tamper=lambda r: r.replace(
                    "inputChars=", "sdk=99 inputChars=", 1)))
            else:
                rows.append(make_row(label))
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("P3: duplicate row field 'sdk'")

    def test_p43_decoded_sha_suffix_junk_fails(self):
        rows = []
        for label in sorted(INPUTS):
            if label == "P43":
                good = sha256_hex("A" * 10_000)
                rows.append(make_row(label, tamper=lambda r: r.replace(
                    "sha256=" + good, "sha256=" + good + "g", 1)))
            else:
                rows.append(make_row(label))
        data, sidecar = build_artifact(rows=rows)
        self.write_artifact(data, sidecar)
        self.assert_problem("P43: truncated decodedCps missing len/sha256")

    def test_placeholder_token_in_main_fails(self):
        data, sidecar = build_artifact()
        self.write_artifact(data, sidecar)
        (self.root / MAIN_REL / "DecodeNumber.kt").write_text(
            "fun decodeNumber(s: String): String { /* PROBE-DEPENDENT P16 */ return s }\n",
            encoding="utf-8",
        )
        self.assert_problem("placeholder token")


if __name__ == "__main__":
    unittest.main()
