"""Offline tests for scripts/provider_results_gen.py (no network, no sends).

All rows here are TEST FIXTURES for provider 'exampleprovider', clearly
fake, and are never published: the shipped JSON rows are publish=false
and the generated page is only ever written into temp directories.

Run:  python3 scripts/test_provider_results_gen.py
  or: python3 -m unittest discover -s scripts -p 'test_provider_results_gen.py'
"""

import copy
import datetime as dt
import importlib.util
import json
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
SCRIPT = HERE / "provider_results_gen.py"
SOURCE_JSON = ROOT / "docs/provider-results/provider-results.json"
ASSET_JSON = ROOT / "app/src/main/assets/provider_results.json"
GENERATED_PAGE = ROOT / "docs/provider-results/voipms.md"

_spec = importlib.util.spec_from_file_location("provider_results_gen", SCRIPT)
gen = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(gen)

AS_OF = dt.date(2026, 6, 2)


def make_row(**overrides):
    row = {
        "id": "provider.exampleprovider.audio-unreliable",
        "provider": "exampleprovider",
        "route": "exampleprovider direct (fixture)",
        "attachmentType": "audio",
        "size": 123456,
        "tier": "unreliable",
        "attempts": 4,
        "arrived": 2,
        "firstDate": "2026-01-05",
        "lastTested": "2026-06-01",
        "statusesSeen": ["EXAMPLE/9.9 499 Attachment refused (fake)"],
        "messageIds": [],
        "carrier": "a Canadian mobile carrier",
        "evidencePath": "lab-not-published/exampleprovider/evidence.txt",
        "resultsPageAnchor": "audio",
        "triggerWhen": "An audio attachment is refused (fake fixture).",
        "fallbackNote": "Send a link instead (fake fixture).",
        "supportMessageTemplate": (
            "Provider refused a {{attachmentType}} attachment of {{size}} "
            "bytes (status: {{status}})."),
        "plainText": "Audio sometimes does not go through (fake fixture).",
        "exactWords": ["Attachment refused"],
        "publish": True,
    }
    row.update(overrides)
    if "attachmentType" in overrides and "resultsPageAnchor" not in overrides:
        row["resultsPageAnchor"] = gen.github_slug(
            gen.SECTION_TITLES[row["attachmentType"]])
    return row


def make_data(rows):
    return {"schemaVersion": 1, "rows": rows}


def render(rows, as_of=AS_OF, **kwargs):
    return gen.render(make_data(rows), as_of=as_of, **kwargs)


def run_cli(*args):
    return subprocess.run([sys.executable, str(SCRIPT), *args],
                          capture_output=True, text=True)


def write_json(path, data):
    Path(path).write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")


def heading_anchors_of(markdown):
    headings = re.findall(r"^#{1,6} (.+)$", markdown, flags=re.MULTILINE)
    return gen.heading_anchors([h.strip() for h in headings])


class ProviderResultsGenTest(unittest.TestCase):
    # -- determinism / ordering -------------------------------------------
    def test_deterministic_rerun_byte_identical_cli(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "in.json"
            out = Path(tmp) / "voipms.md"
            write_json(src, make_data([make_row()]))
            first = run_cli("--input", str(src), "--output", str(out),
                            "--as-of", "2026-06-02")
            self.assertEqual(first.returncode, 0, first.stdout + first.stderr)
            first_bytes = out.read_bytes()
            second = run_cli("--input", str(src), "--output", str(out),
                             "--as-of", "2026-06-02")
            self.assertEqual(second.returncode, 0, second.stdout + second.stderr)
            self.assertEqual(first_bytes, out.read_bytes())
            self.assertEqual(first_bytes.decode(),
                             render([make_row()]))

    def test_stable_order_regardless_of_input_order(self):
        audio = make_row()
        video = make_row(id="provider.exampleprovider.video-not-carried",
                         attachmentType="video", tier="fails", arrived=0)
        forward = render([audio, video])
        reversed_out = render([video, audio])
        self.assertEqual(forward, reversed_out)
        self.assertLess(forward.index("### Audio"), forward.index("### Video"))

    # -- stale wording ------------------------------------------------------
    def test_stale_wording_over_90_days_and_boundary(self):
        last = dt.date(2026, 6, 1)
        fresh = render([make_row()], as_of=last + dt.timedelta(days=90))
        self.assertIn("last tested 2026-06-01\n", fresh)
        self.assertNotIn("not recently tested", fresh)
        stale = render([make_row()], as_of=last + dt.timedelta(days=91))
        self.assertIn(
            "last tested 2026-06-01, results older than 90 days shown "
            "as not recently tested", stale)

    # -- anchors ------------------------------------------------------------
    def test_anchor_slug_github_rules(self):
        self.assertEqual(gen.github_slug("voip.ms"), "voipms")
        self.assertEqual(gen.github_slug("Provider results"), "provider-results")
        self.assertEqual(
            gen.github_slug("SIP/2.0 488 Not acceptable here"),
            "sip20-488-not-acceptable-here")
        self.assertEqual(gen.github_slug("under_score Heading!"),
                         "under_score-heading")
        self.assertEqual(gen.heading_anchors(["Audio", "Audio", "Audio"]),
                         ["audio", "audio-1", "audio-2"])

    def test_generated_file_exists_and_anchor_resolves_to_heading(self):
        rows = [make_row(),
                make_row(id="provider.exampleprovider.video-not-carried",
                         attachmentType="video", tier="fails", arrived=0)]
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "in.json"
            out = Path(tmp) / "voipms.md"
            write_json(src, make_data(rows))
            result = run_cli("--input", str(src), "--output", str(out),
                             "--as-of", "2026-06-02")
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertTrue(out.is_file())
            anchors = heading_anchors_of(out.read_text(encoding="utf-8"))
            for row in rows:
                self.assertIn(row["resultsPageAnchor"], anchors)

    def test_repo_link_target_stub(self):
        # Steve test (b) stub for the shipped tree: once the real page
        # lands, every published row's anchor must resolve to a heading
        # in it. Until then the page legitimately does not exist in this
        # slice (real rows land later), so this skips instead of failing.
        if not GENERATED_PAGE.is_file():
            self.skipTest(
                "docs/provider-results/voipms.md lands with real rows; "
                "anchor resolution is covered on the generated temp page")
        data = json.loads(SOURCE_JSON.read_text(encoding="utf-8"))
        anchors = heading_anchors_of(GENERATED_PAGE.read_text(encoding="utf-8"))
        for row in data["rows"]:
            if row["publish"]:
                self.assertIn(row["resultsPageAnchor"], anchors)

    # -- sanitization (fail-closed) -----------------------------------------
    def test_sanitizer_10digit_unmarked_fails(self):
        rows = [make_row(statusesSeen=["EXAMPLE 5550101234 (fake)"])]
        with self.assertRaisesRegex(gen.GenError, "sanitization"):
            render(rows)

    def test_sanitizer_formatted_phone_fails(self):
        rows = [make_row(plainText="Call 555-010-1234 (fake fixture).")]
        with self.assertRaisesRegex(gen.GenError, "sanitization"):
            render(rows)

    def test_sanitizer_lab_host_fails(self):
        rows = [make_row(fallbackNote="Relay via pbx-lab.local (fake fixture).")]
        with self.assertRaisesRegex(gen.GenError, "sanitization"):
            render(rows)

    def test_sanitizer_email_address_fails(self):
        rows = [make_row(triggerWhen="contact alice@example.com before send (fake).")]
        with self.assertRaisesRegex(gen.GenError, "sanitization"):
            render(rows)

    def test_sanitizer_single_label_lab_host_fails(self):
        rows = [make_row(triggerWhen="contact labbox before send (fake).")]
        with self.assertRaisesRegex(gen.GenError, "sanitization"):
            render(rows)

    def test_sanitizer_single_label_internalgw_host_fails(self):
        rows = [make_row(triggerWhen="contact internalgw before send (fake).")]
        with self.assertRaisesRegex(gen.GenError, "sanitization"):
            render(rows)

    def test_sanitizer_internal_domain_label_fails(self):
        rows = [make_row(triggerWhen="contact internal.example.com (fake).")]
        with self.assertRaisesRegex(gen.GenError, "sanitization"):
            render(rows)

    def test_sanitizer_labelled_account_id_fails(self):
        rows = [make_row(triggerWhen="account acct-7788 used (fake).")]
        with self.assertRaisesRegex(gen.GenError, "sanitization"):
            render(rows)

    def test_sanitizer_labelled_account_id_glued_fails(self):
        rows = [make_row(fallbackNote="login acct7788 (fake).")]
        with self.assertRaisesRegex(gen.GenError, "sanitization"):
            render(rows)

    def test_sanitizer_marker_stopwords_still_publish(self):
        row = make_row(fallbackNote="the label and collaboration stay (fake).")
        out = render([row])
        self.assertIn("the label and collaboration stay (fake).", out)

    def test_sanitizer_ipv4_fails(self):
        rows = [make_row(triggerWhen="Host 192.168.1.20 (fake fixture).")]
        with self.assertRaisesRegex(gen.GenError, "sanitization"):
            render(rows)

    def test_sanitizer_token_assignment_fails(self):
        rows = [make_row(plainText="token=FAKESECRETFAKESECRET (fake fixture).")]
        with self.assertRaisesRegex(gen.GenError, "sanitization"):
            render(rows)

    def test_sanitization_failure_writes_nothing_cli(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "in.json"
            out = Path(tmp) / "voipms.md"
            write_json(src, make_data(
                [make_row(statusesSeen=["EXAMPLE 5550101234 (fake)"])]))
            out.write_text("sentinel\n", encoding="utf-8")
            result = run_cli("--input", str(src), "--output", str(out),
                             "--as-of", "2026-06-02")
            self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
            self.assertIn("sanitization", result.stderr)
            self.assertEqual(out.read_text(encoding="utf-8"), "sentinel\n")

    # -- publishing rules -----------------------------------------------------
    def test_marked_message_id_published_unmarked_omitted(self):
        row = make_row(messageIds=[
            {"value": "1234567890", "mayPublish": True},
            {"value": "example-unmarked-9999", "mayPublish": False},
        ])
        out = render([row])
        self.assertIn("1234567890", out)
        self.assertNotIn("example-unmarked-9999", out)

    def test_carrier_substituted_with_generic_phrase(self):
        row = make_row(carrier="FakeTel Mobile (planted fixture name)")
        out = render([row])
        self.assertIn("Carrier: a Canadian mobile carrier", out)
        self.assertNotIn("FakeTel", out)

    def test_evidence_path_never_rendered(self):
        out = render([make_row()])
        self.assertNotIn("evidencePath", out)
        self.assertNotIn("lab-not-published", out)

    def test_exact_status_and_words_rendered_verbatim(self):
        row = make_row(
            attachmentType="video", tier="fails", arrived=0,
            statusesSeen=["EXAMPLE/9.9 488 Not acceptable here (fake)"],
            exactWords=["EXAMPLE/9.9 488 Not acceptable here (fake)",
                        "Server: exampleprovider.invalid (fake)"])
        out = render([row])
        self.assertIn("`EXAMPLE/9.9 488 Not acceptable here (fake)`", out)
        self.assertIn("`Server: exampleprovider.invalid (fake)`", out)

    def test_unpublished_rows_excluded_by_default(self):
        shipped = json.loads(SOURCE_JSON.read_text(encoding="utf-8"))
        default_out = gen.render(shipped)
        self.assertNotIn("exampleprovider", default_out)
        self.assertIn("provider.voipms.audio-mp3-40kb-token", default_out)
        fixtures = {"schemaVersion": 1, "rows": [r for r in shipped["rows"] if r["provider"] == "exampleprovider"]}
        fixture_out = gen.render(fixtures, include_unpublished=True)
        self.assertIn("provider.exampleprovider.audio-unreliable", fixture_out)
        self.assertNotIn("example-msg-unmarked-0002", fixture_out)

    # -- E3-2 anchor scoping ---------------------------------------------------
    def test_two_real_providers_shared_kind_get_provider_prefixed_anchors(self):
        rows = [make_row(id="provider.acme.audio-test", provider="acme",
                         attachmentType="audio", tier="works",
                         resultsPageAnchor="audio-acme"),
                make_row(id="provider.voipms.audio-test", provider="voip.ms",
                         attachmentType="audio", tier="works",
                         resultsPageAnchor="audio-voipms"),
                make_row(id="provider.voipms.video-test", provider="voip.ms",
                         attachmentType="video", tier="works", arrived=0,
                         resultsPageAnchor="video")]
        out = render(rows)
        self.assertIn("### Audio (acme)", out)
        self.assertIn("### Audio (voip.ms)", out)
        slugs = heading_anchors_of(out)
        self.assertIn("audio-acme", slugs)
        self.assertIn("audio-voipms", slugs)
        self.assertIn("video", slugs)
        self.assertEqual(slugs.count("audio-voipms"), 1)

    def test_include_unpublished_cli_exit_zero_with_shipped_fixtures(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "full.md"
            result = run_cli("--input", str(SOURCE_JSON), "--output", str(out),
                             "--include-unpublished")
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("provider.exampleprovider.audio-unreliable",
                          out.read_text(encoding="utf-8"))
            self.assertIn("provider.voipms.audio-mp3-40kb-token",
                          out.read_text(encoding="utf-8"))

    def test_shipped_default_page_byte_equals_committed_page(self):
        shipped = json.loads(SOURCE_JSON.read_text(encoding="utf-8"))
        self.assertEqual(gen.render(shipped),
                         GENERATED_PAGE.read_text(encoding="utf-8"))

    # -- E3-1 interim wording flag --------------------------------------------
    def test_interim_plaintext_status_renders_flag_line(self):
        row = make_row(plainText="draft wording (fake fixture).",
                       plainTextStatus="INTERIM draft, product-lead approval owed")
        out = render([row])
        self.assertIn("  - Plain text: draft wording (fake fixture).", out)
        self.assertIn("  - Wording: INTERIM draft, product-lead approval owed", out)

    def test_final_wording_rows_render_no_flag_line(self):
        row = make_row(plainText="final wording (fake fixture).")
        out = render([row])
        self.assertNotIn("Wording:", out)
        row2 = make_row(plainText="approved wording (fake fixture).",
                        plainTextStatus="approved by product lead")
        out2 = render([row2])
        self.assertNotIn("Wording:", out2)

    def test_plaintextstatus_validation_optional_string_or_null(self):
        good = make_row(plainText="w (fake).", plainTextStatus=None)
        render([good])
        for bad in (True, 5, ["INTERIM"], ""):
            row = make_row(plainText="w (fake).", plainTextStatus=bad)
            with self.subTest(value=bad), self.assertRaises(gen.GenError):
                render([row])

    def test_template_placeholders_rendered_and_row_fields_shown(self):
        out = render([make_row()])
        self.assertIn("123,456 bytes", out)
        self.assertIn("Attempts: 4; arrived: 2", out)
        self.assertIn("{{attachmentType}}", out)
        self.assertIn("{{status}}", out)

    # -- validation -----------------------------------------------------------
    def test_validation_rejects_bad_rows(self):
        cases = {}

        def mutated(name, fn):
            row = make_row()
            fn(row)
            cases[name] = row

        mutated("bad tier", lambda r: r.update(tier="sometimes"))
        mutated("arrived>attempts", lambda r: r.update(arrived=99))
        mutated("unknown placeholder",
                lambda r: r.update(
                    supportMessageTemplate="call {{phone}} (fake)"))
        mutated("lastTested before firstDate",
                lambda r: r.update(lastTested="2025-01-01"))
        mutated("missing field", lambda r: r.pop("plainText"))
        mutated("anchor mismatch", lambda r: r.update(resultsPageAnchor="wrong"))
        mutated("bad attachmentType", lambda r: r.update(attachmentType="mp3"))
        mutated("bool size", lambda r: r.update(size=True))
        for name, row in cases.items():
            with self.subTest(case=name), self.assertRaises(gen.GenError):
                render([copy.deepcopy(row)])
        with self.subTest(case="duplicate id"), self.assertRaises(gen.GenError):
            render([make_row(), make_row()])

    # -- CLI check mode -------------------------------------------------------
    def test_check_mode_passes_then_fails_after_tamper(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "in.json"
            out = Path(tmp) / "voipms.md"
            write_json(src, make_data([make_row()]))
            write = run_cli("--input", str(src), "--output", str(out),
                            "--as-of", "2026-06-02")
            self.assertEqual(write.returncode, 0, write.stdout + write.stderr)
            ok = run_cli("--input", str(src), "--output", str(out),
                         "--as-of", "2026-06-02", "--check")
            self.assertEqual(ok.returncode, 0, ok.stdout + ok.stderr)
            out.write_text(out.read_text(encoding="utf-8") + "tampered\n",
                           encoding="utf-8")
            bad = run_cli("--input", str(src), "--output", str(out),
                          "--as-of", "2026-06-02", "--check")
            self.assertEqual(bad.returncode, 1, bad.stdout + bad.stderr)

    # -- shipped tree guards ----------------------------------------------------
    def test_shipped_json_fixtures_unpublished_real_rows_published(self):
        data = json.loads(SOURCE_JSON.read_text(encoding="utf-8"))
        self.assertTrue(data["rows"])
        real = [row for row in data["rows"] if row["provider"] == "voip.ms"]
        self.assertTrue(real)
        for row in real:
            self.assertIs(row["publish"], True)
        for row in data["rows"]:
            if row["provider"] == "exampleprovider":
                self.assertIs(row["publish"], False)

    def test_asset_copy_byte_identical_to_source_json(self):
        self.assertEqual(SOURCE_JSON.read_bytes(), ASSET_JSON.read_bytes())


if __name__ == "__main__":
    unittest.main()
