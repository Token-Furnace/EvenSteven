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


class LeakhuntFixTests(unittest.TestCase):
    """Planted leak-hunt regression tests: every bypass case fails closed
    (CLI exit 1, error output, nothing written) and every false-positive
    control still renders."""

    def _reject_cli(self, rows, case):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "in.json"
            out = Path(tmp) / "voipms.md"
            write_json(src, make_data(rows))
            out.write_text("sentinel\n", encoding="utf-8")
            result = run_cli("--input", str(src), "--output", str(out),
                             "--as-of", "2026-06-02")
            self.assertEqual(result.returncode, 1,
                             "%s: rc=%d err=%r" % (case, result.returncode,
                                                   result.stderr))
            self.assertTrue(result.stderr.strip(),
                            "%s: no error output" % case)
            self.assertNotIn("wrote", result.stdout)
            self.assertEqual(out.read_text(encoding="utf-8"), "sentinel\n",
                             "%s: output written on failure" % case)

    def _renders(self, rows, case):
        try:
            out = render(rows)
        except gen.GenError as exc:
            self.fail("%s: control failed closed: %s" % (case, exc))
        return out

    # -- item 1: marked message id exact-span exemption ----------------------
    def test_item1_marked_id_smuggle_rejected(self):
        smuggle = ["11195370 pve.warp-tailnet-lab.ts.net",
                   "11195370 Bearer abcdef123456",
                   "11195370 ops@example.com",
                   "11195370 604-555-0101",
                   "11195370 sip:alice@voip.ms"]
        for value in smuggle:
            with self.subTest(value=value):
                self._reject_cli(
                    [make_row(messageIds=[{"value": value, "mayPublish": True}])],
                    "F141 smuggle %r" % value)

    def test_item1_marked_id_host_glued_rejected(self):
        self._reject_cli(
            [make_row(messageIds=[{"value": "11195370-pve.corp", "mayPublish": True}])],
            "F141 glued host")

    def test_item1_marked_id_shape_digits_allowed(self):
        out = self._renders(
            [make_row(messageIds=[{"value": "1234567890", "mayPublish": True},
                                 {"value": "123456789012", "mayPublish": True}])],
            "F140/F150 marked digit ids render")
        self.assertIn("1234567890", out)
        self.assertIn("123456789012", out)

    def test_item1_marked_id_exact_span_exemption_note(self):
        row = make_row(messageIds=[{"value": "11195370", "mayPublish": True}],
                       fallbackNote="id 11195370 here (fake)")
        out = self._renders([row], "F147 marked id in note")
        self.assertIn("id 11195370 here (fake)", out)

    def test_item1_marked_id_prefix_run_in_note_caught(self):
        row = make_row(messageIds=[{"value": "11195370", "mayPublish": True}],
                       fallbackNote="id 1119537012345 (fake)")
        self._reject_cli([row], "F151")

    def test_item1_marked_id_host_after_id_in_note_caught(self):
        row = make_row(messageIds=[{"value": "11195370", "mayPublish": True}],
                       fallbackNote="id 11195370 pve.warp-tailnet-lab.ts.net")
        self._reject_cli([row], "F146")

    def test_item1_unmarked_10digit_message_id_caught(self):
        row = make_row(messageIds=[{"value": "1234567890", "mayPublish": False}])
        self._reject_cli([row], "F010")

    # -- item 2: formatted phone separators ----------------------------------
    def test_item2_formatted_phone_separator_bypasses_caught(self):
        texts = ["call 555/555/0101", "call 555\n555\n0101", "call 555\t555\t0101",
                 "call 555\u00a0555\u00a00101", "call 555_555_0101",
                 "call 555-555-0101x12", "call (555) 555-0101",
                 "call 555 - 555 . 0101", "call +1 555 555 0101"]
        for text in texts:
            with self.subTest(text=text):
                self._reject_cli([make_row(plainText=text)], "F024-F030 %r" % text)

    def test_item2_formatted_phone_inline_output_scanned(self):
        self._reject_cli([make_row(fallbackNote="call 555\n555\n0101")],
                         "F025 inline")

    # -- item 3: email / SIP / URI -------------------------------------------
    def test_item3_email_sip_uri_caught(self):
        texts = ["contact ops@example.com", "alice@voip.ms", "see mailto:",
                 "uri sip:5551234567", "see www.example.com/path",
                 "see example.com/path", "ftp:/example.com",
                 "https://example.com", "sip:alice@pbx.ts.net"]
        for text in texts:
            with self.subTest(text=text):
                self._reject_cli([make_row(fallbackNote="x " + text)],
                                 "F100-F109 %r" % text)

    def test_item3_public_provider_domain_kept(self):
        out = self._renders([make_row(route="voip.ms token route")], "voip.ms keep")
        self.assertIn("voip.ms token route", out)

    # -- item 4: IPv4 boundary / IPv6 -----------------------------------------
    def test_item4_ipv4_glued_and_ipv6_caught(self):
        texts = ["x10.0.0.5", "ip_10.0.0.5", "fd7a:115c:a1e0::1", "::1",
                 "fe80::1"]
        for text in texts:
            with self.subTest(text=text):
                self._reject_cli([make_row(fallbackNote="x " + text)],
                                 "F086-F089 %r" % text)

    def test_item4_port_and_time_controls_pass(self):
        self._renders([make_row(fallbackNote="at 12:30 on host:5060")],
                      "port/time control")

    # -- item 5: tailnet / hostname classes -----------------------------------
    def test_item5_host_classes_caught(self):
        texts = ["pve.tailnet.ts.net", "pve.tail1234.ts.net", "warp-tailnet-lab",
                 "pve", "vm-1042", "pve.localdomain", "pve.corp"]
        for text in texts:
            with self.subTest(text=text):
                self._reject_cli([make_row(fallbackNote="x " + text)],
                                 "F063b-F068 F071 %r" % text)

    def test_item5_ordinary_words_control_pass(self):
        out = self._renders(
            [make_row(fallbackNote="the label and collaboration stay available")],
            "ordinary words")
        self.assertIn("the label and collaboration stay available", out)

    # -- item 6: bare 6-9 digit account ids -----------------------------------
    def test_item6_bare_account_ids_caught(self):
        texts = ["account 12345678", "acct=48213", "voip.ms account 12345678",
                 "bare 12345678 run"]
        for text in texts:
            with self.subTest(text=text):
                self._reject_cli([make_row(fallbackNote="x " + text)],
                                 "F011/F012/F014 %r" % text)

    def test_item6_dashed_dates_control_pass(self):
        self._renders([make_row(fallbackNote="tested 2026-01-05 and 2026-06-01")],
                      "dates control")

    # -- item 7: token regex gaps ----------------------------------------------
    def test_item7_token_gaps_caught(self):
        texts = ["base64url abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_",
                 "39char AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA==",
                 "32hex aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                 "Bearer abc123", "token is abc123"]
        for text in texts:
            with self.subTest(text=text):
                self._reject_cli([make_row(fallbackNote="x " + text)],
                                 "F045-F048 %r" % text[:30])

    def test_item7_token_ordinary_words_control_pass(self):
        self._renders([make_row(fallbackNote="token bucket full of water")],
                      "token ordinary")

    # -- item 8: carrier brands in free text ------------------------------------
    def test_item8_carrier_brands_caught(self):
        brands = ["Telus Mobility", "Rogers", "bell", "vodafone", "atnt",
                  "Verizon", "tmobile", "sprint", "koodo", "fido", "virgin",
                  "chatr", "publicmobile", "sasktel", "videotron"]
        for brand in brands:
            with self.subTest(brand=brand):
                self._reject_cli([make_row(fallbackNote="on %s egress" % brand)],
                                 "F122 %r" % brand)
        self._reject_cli([make_row(route="voip.ms via Telus Mobility egress")],
                         "F122 route")
        self._reject_cli([make_row(plainText="Rogers rejects")], "F123 plainText")
        self._reject_cli([make_row(triggerWhen="Telus Mobility applies")],
                         "F124 triggerWhen")

    def test_item8_carrier_field_generic_control(self):
        out = self._renders([make_row(carrier="Telus Mobility")],
                            "F120 carrier generic")
        self.assertIn("Carrier: a Canadian mobile carrier", out)
        self.assertNotIn("Telus", out)
        self._reject_cli([make_row(carrier="Telus 604-555-0101")], "F121")

    # -- item 9: github-slugger anchors ------------------------------------------
    def test_item9_resuffix_collision_matches_slugger(self):
        anchors = gen.heading_anchors(
            ["Provider results", "Audio", "Audio", "Audio-1", "Audio"])
        self.assertEqual(anchors[-4:], ["audio", "audio-1", "audio-1-1", "audio-2"])

    def test_item9_provider_case_sort_anchors_correct(self):
        rows = [make_row(id="provider.zeta.audio-test", provider="Zeta",
                         attachmentType="audio", tier="works",
                         resultsPageAnchor="audio-zeta"),
                make_row(id="provider.beta.audio-test", provider="beta",
                         attachmentType="audio", tier="works",
                         resultsPageAnchor="audio-beta")]
        out = render(rows)
        self.assertLess(out.index("## beta"), out.index("## Zeta"))
        self.assertLess(out.index("### Audio (beta)"), out.index("### Audio (Zeta)"))
        slugs = heading_anchors_of(out)
        self.assertEqual(slugs.count("audio-beta"), 1)
        self.assertEqual(slugs.count("audio-zeta"), 1)

    # -- item 10: unicode / entity obfuscation -----------------------------------
    def test_item10_entity_zwsp_shy_digits_caught(self):
        texts = ["call &#53;&#53;&#53;&#53;&#53;&#53;&#48;&#49;&#48;&#49;",
                 "call 555555\u200b0101", "call 555555\u00ad0101",
                 "call \uff11\uff10\uff10\uff10\uff10\uff10\uff10\uff10\uff10\uff10"]
        for text in texts:
            with self.subTest(text=text):
                self._reject_cli([make_row(plainText=text)],
                                 "F162-F170 %r" % text[:24])

    def test_item10_plain_text_control_clean(self):
        self._renders([make_row(plainText="Audio sometimes does not go through.")],
                      "plain control")

    # -- item 11: evidencePath full checks ----------------------------------------
    def test_item11_evidence_path_full_checks_caught(self):
        paths = ["lab-not-published/pve.tailnet.ts.net/x.log",
                 "lab-not-published/555-555-0101/x.log",
                 "lab-not-published/token=abc123/x.log",
                 "lab-not-published/ops@example.com/x.log"]
        for path in paths:
            with self.subTest(path=path):
                self._reject_cli([make_row(evidencePath=path)],
                                 "F191/F194-F196 %r" % path[:40])

    def test_item11_evidence_path_standard_control(self):
        self._renders([make_row()], "F190 standard evidence")

    # -- item 12: spoofed markers ---------------------------------------------------
    def test_item12_spoofed_markers_caught(self):
        self._reject_cli([make_row(fallbackNote="see lab-not-published/x.log")],
                         "F132")
        self._reject_cli([make_row(fallbackNote="Carrier: Telus Mobility")],
                         "fake Carrier line")

    def test_item12_ordinary_note_control(self):
        self._renders(
            [make_row(fallbackNote="per carrier results can change")],
            "ordinary note")


if __name__ == "__main__":
    unittest.main()
