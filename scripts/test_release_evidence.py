#!/usr/bin/env python3
"""Synthetic tests for release-evidence.py. Stdlib only; no real APKs/builds.

Run from repo root:  python3 -m unittest scripts.test_release_evidence -v
(or)                  python3 scripts/test_release_evidence.py
"""

import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "release-evidence.py"
COMMIT = "0123456789abcdef0123456789abcdef01234567"
GENERATED_AT = "2026-12-17T12:00:00Z"

RUNNER_ENV_VARS = (
    "RUNNER_LABEL",
    "RUNNER_NAME",
    "RUNNER_OS",
    "RUNNER_ENVIRONMENT",
    "IMAGEOS",
    "IMAGE_OS",
    "GITHUB_EVENT_NAME",
    "GITHUB_REF",
    "ANDROID_NDK_HOME",
)


def sha256_of(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


class ReleaseEvidenceTest(unittest.TestCase):
    def setUp(self):
        self._tmpdir = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmpdir.cleanup)
        self.root = Path(self._tmpdir.name)

        # Fake dist: zip-based .apk/.aab with lib/<abi>/ entries.
        self.dist = self.root / "dist"
        self.dist.mkdir()
        self.apk = self.dist / "app-release-unsigned.apk"
        with zipfile.ZipFile(self.apk, "w") as archive:
            archive.writestr("classes.dex", b"fake dex")
            archive.writestr("lib/arm64-v8a/libfoo.so", b"fake arm64 lib")
            archive.writestr("lib/armeabi-v7a/libfoo.so", b"fake arm lib")
        self.aab = self.dist / "app-release.aab"
        with zipfile.ZipFile(self.aab, "w") as archive:
            archive.writestr("base/manifest/AndroidManifest.xml", b"<x/>")
            archive.writestr("base/lib/arm64-v8a/libbar.so", b"fake aab lib")
        (self.dist / "commit.txt").write_text(COMMIT + "\n", encoding="utf-8")
        (self.dist / "SHA256SUMS").write_text(
            f"{sha256_of(self.apk)}  app-release-unsigned.apk\n", encoding="utf-8"
        )

        # Synthetic JUnit XML: multiple suites/files, incl. a nested dir and
        # a <testsuites> wrapper (guards the runs[0]-only peer correction).
        self.results = self.root / "test-results"
        (self.results / "nested/deeper").mkdir(parents=True)
        (self.results / "TEST-a.xml").write_text(
            '<testsuite name="a" tests="3" failures="1" errors="0" skipped="1"/>',
            encoding="utf-8",
        )
        (self.results / "nested/deeper/TEST-b.xml").write_text(
            "<testsuites>"
            '<testsuite name="b1" tests="2" failures="0" errors="1" skipped="0"/>'
            '<testsuite name="b2" tests="4" failures="0" errors="0" skipped="1"/>'
            "</testsuites>",
            encoding="utf-8",
        )
        # total 9, failed 2 (1 failure + 1 error folded), errors 1 (subset
        # of failed), skipped 2 -> passed 5

        # Synthetic gradle wrapper + fake NDK for the toolchain snapshot.
        wrapper_dir = self.root / "gradle/wrapper"
        wrapper_dir.mkdir(parents=True)
        self.wrapper_props = wrapper_dir / "gradle-wrapper.properties"
        self.wrapper_props.write_text(
            "distributionUrl=https\\://services.gradle.org/distributions/"
            "gradle-8.11.1-bin.zip\n",
            encoding="utf-8",
        )
        self.ndk = self.root / "fake-ndk"
        self.ndk.mkdir()
        (self.ndk / "source.properties").write_text(
            "Pkg.Description = Android NDK\nPkg.Revision = 27.2.12479018\n",
            encoding="utf-8",
        )

        self.toolchain_file = self.root / "toolchain.json"
        self.manifest_file = self.root / "release-evidence.json"

    def run_cli(self, *args, cwd=None, env_extra=None):
        env = dict(os.environ)
        for name in RUNNER_ENV_VARS:
            env.pop(name, None)
        if env_extra:
            env.update(env_extra)
        return subprocess.run(
            [sys.executable, str(SCRIPT), *[str(a) for a in args]],
            cwd=str(cwd or self.root),
            env=env,
            capture_output=True,
            text=True,
        )

    def snapshot(self, *extra_args):
        result = self.run_cli(
            "snapshot-toolchain",
            "--out",
            self.toolchain_file,
            "--ndk",
            self.ndk,
            "--java",
            self.root / "no-such-java",
            "--go",
            self.root / "no-such-go",
            *extra_args,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        return json.loads(self.toolchain_file.read_text(encoding="utf-8"))

    def generate(self, dist=None, results=None, **overrides):
        args = [
            "generate",
            "--dist",
            dist or self.dist,
            "--test-results",
            results or self.results,
            "--toolchain",
            self.toolchain_file,
            "--source-commit",
            COMMIT,
            "--source-ref",
            "refs/tags/v1.1.9",
            "--workflow-run",
            "12345:2",
            "--gate",
            "build-and-test=pass",
            "--gate",
            "verify-release-16k=pass",
            "--out",
            self.manifest_file,
            "--generated-at",
            GENERATED_AT,
        ]
        args.extend(overrides.pop("extra", []))
        extra_env = overrides.pop("env_extra", None) or {}
        for key, value in overrides.items():
            args.extend([f"--{key.replace('_', '-')}", value])
        result = self.run_cli(
            *args,
            env_extra={
                "GITHUB_EVENT_NAME": "push",
                "GITHUB_REF": "refs/tags/v1.1.9",
                **extra_env,
            },
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        return json.loads(self.manifest_file.read_text(encoding="utf-8"))

    def verify(self):
        return self.run_cli(
            "verify",
            self.manifest_file,
            "--dist",
            self.dist,
            "--test-results",
            self.results,
        )

    def junit_run(self, *documents):
        """Generate from the given JUnit XML documents; return the run totals."""
        results = Path(tempfile.mkdtemp(dir=self.root))
        for index, xml in enumerate(documents):
            path = results / f"TEST-{index}.xml"
            if isinstance(xml, bytes):
                path.write_bytes(xml)
            else:
                path.write_text(xml, encoding="utf-8")
        manifest = self.generate(results=results)
        return manifest["tests"]["runs"][0]

    def test_snapshot_parses_pkg_revision_and_gradle_wrapper(self):
        toolchain = self.snapshot()
        self.assertEqual(toolchain["ndk"], "27.2.12479018")
        self.assertEqual(toolchain["gradle_version"], "8.11.1")
        self.assertEqual(
            toolchain["gradle_wrapper_sha256"], sha256_of(self.wrapper_props)
        )
        self.assertEqual(toolchain["jdk"], "unknown")
        self.assertEqual(toolchain["go"], "unknown")
        self.assertEqual(toolchain["runner"], "unknown")

    def test_snapshot_missing_ndk_degrades_to_null(self):
        result = self.run_cli(
            "snapshot-toolchain",
            "--out",
            self.toolchain_file,
            "--ndk",
            self.root / "no-such-ndk",
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        toolchain = json.loads(self.toolchain_file.read_text(encoding="utf-8"))
        self.assertIsNone(toolchain["ndk"])

    def test_generate_verify_roundtrip(self):
        toolchain = self.snapshot()
        manifest = self.generate()

        self.assertEqual(manifest["schema"], "evensteven.release-evidence/v1")
        self.assertEqual(manifest["generated_at"], GENERATED_AT)
        self.assertEqual(
            manifest["workflow"],
            {
                "run_id": "12345",
                "run_attempt": 2,
                "event": "push",
                "ref": "refs/tags/v1.1.9",
            },
        )
        self.assertEqual(
            manifest["source"],
            {"commit": COMMIT, "ref": "refs/tags/v1.1.9", "dirty": False},
        )
        self.assertEqual(manifest["toolchain"], toolchain)
        self.assertEqual(
            manifest["gates"],
            {"build-and-test": "pass", "verify-release-16k": "pass"},
        )

        names = [a["name"] for a in manifest["artifacts"]]
        self.assertEqual(names, sorted(names))
        self.assertEqual(set(names), {"app-release-unsigned.apk", "app-release.aab"})
        by_name = {a["name"]: a for a in manifest["artifacts"]}
        apk = by_name["app-release-unsigned.apk"]
        self.assertEqual(apk["sha256"], sha256_of(self.apk))
        self.assertEqual(apk["size"], self.apk.stat().st_size)
        self.assertEqual(apk["abis_present"], ["arm64-v8a", "armeabi-v7a"])
        aab = by_name["app-release.aab"]
        self.assertEqual(aab["sha256"], sha256_of(self.aab))
        self.assertEqual(aab["abis_present"], ["arm64-v8a"])
        for artifact in manifest["artifacts"]:
            self.assertFalse(artifact["signer"]["signed"])
            self.assertIsNone(artifact["signer"]["cert_sha256"])
            self.assertIsNone(artifact["signer"]["upload_cert_sha256"])
            self.assertIsNone(artifact["signer"]["app_signing_cert_sha256"])
            self.assertEqual(artifact["libraries"], [])
            self.assertEqual(artifact["native_gate"], "not_checked")

        self.assertEqual(
            manifest["checksum_files"]["SHA256SUMS"],
            sha256_of(self.dist / "SHA256SUMS"),
        )
        self.assertEqual(
            manifest["checksum_files"]["commit.txt"],
            sha256_of(self.dist / "commit.txt"),
        )
        self.assertEqual(
            manifest["tests"]["runs"],
            [
                {
                    "name": "gradle-jvm",
                    "total": 9,
                    "passed": 5,
                    "failed": 2,
                    "errors": 1,
                    "skipped": 2,
                }
            ],
        )
        self.assertEqual(manifest["tests"]["instrumentation"], "not-run")

        result = self.verify()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("OK", result.stdout)

    def test_junit_testcase_nodes_win_over_lying_suite_attributes(self):
        run = self.junit_run(
            '<testsuite name="a" tests="99" failures="98" errors="97" skipped="96">'
            '<testcase name="ok"/>'
            '<testcase name="bad"><failure message="boom"/></testcase>'
            '<testcase name="err"><error message="crash"/></testcase>'
            '<testcase name="skip"><skipped/></testcase>'
            "</testsuite>"
        )
        self.assertEqual(
            run,
            {
                "name": "gradle-jvm",
                "total": 4,
                "passed": 1,
                "failed": 2,
                "errors": 1,
                "skipped": 1,
            },
        )

    def test_junit_error_folds_into_failed(self):
        run = self.junit_run(
            '<testsuite name="a" tests="1" failures="0" errors="1">'
            '<testcase name="err"><error message="crash"/></testcase>'
            "</testsuite>"
        )
        self.assertEqual(run["total"], 1)
        self.assertEqual(run["failed"], 1)
        self.assertEqual(run["errors"], 1)
        self.assertEqual(run["passed"], 0)

    def test_junit_failure_wins_over_skipped(self):
        run = self.junit_run(
            '<testsuite name="a">'
            '<testcase name="both"><failure/><error/><skipped/></testcase>'
            '<testcase name="skip"><skipped/></testcase>'
            "</testsuite>"
        )
        self.assertEqual(
            run,
            {
                "name": "gradle-jvm",
                "total": 2,
                "passed": 0,
                "failed": 1,
                "errors": 1,
                "skipped": 1,
            },
        )

    def test_junit_doctype_is_rejected(self):
        run = self.junit_run(
            '<!DOCTYPE testsuite [<!ENTITY payload "boom">]>'
            '<testsuite name="a" tests="1">'
            '<testcase name="a"><failure message="&payload;"/></testcase>'
            "</testsuite>"
        )
        self.assertEqual(
            run,
            {
                "name": "gradle-jvm",
                "total": 0,
                "passed": 0,
                "failed": 0,
                "errors": 0,
                "skipped": 0,
            },
        )

    def test_junit_doctype_utf16_is_rejected(self):
        # UTF-16 DOCTYPEs bypass an ASCII-only byte scan (checker-found
        # bypass of the #587 guard); NUL-stripping must catch LE/BE,
        # with or without BOM.
        xml = (
            '<?xml version="1.0" encoding="UTF-16"?>'
            '<!DOCTYPE testsuite [<!ENTITY payload "boom">]>'
            '<testsuite name="a" tests="1">'
            '<testcase name="a"><failure message="&payload;"/></testcase>'
            "</testsuite>"
        )
        for encoded in (
            xml.encode("utf-16"),  # LE + BOM
            xml.encode("utf-16-le"),  # LE, no BOM
            xml.encode("utf-16-be"),  # BE, no BOM
        ):
            run = self.junit_run(encoded)
            self.assertEqual(run["total"], 0)
            self.assertEqual(run["failed"], 0)

    def test_junit_bogus_encoding_skipped_not_crash(self):
        run = self.junit_run(
            '<?xml version="1.0" encoding="bogus"?>'
            '<testsuite tests="1"><testcase name="a"/></testsuite>'
        )
        self.assertEqual(run["total"], 0)

    def test_junit_inf_attributes_do_not_crash(self):
        run = self.junit_run('<testsuite tests="inf" failures="1e999"/>')
        self.assertEqual(run["total"], 0)

    def test_verify_accepts_pre587_failed_convention(self):
        manifest = self.generate()
        run = manifest["tests"]["runs"][0]
        self.assertGreaterEqual(run["errors"], 1)
        # Pre-#587 convention: failed excluded errors. Same schema
        # string, so verify must accept it; generate writes new style.
        run["failed"] -= run["errors"]
        self.manifest_file.write_text(
            json.dumps(manifest), encoding="utf-8"
        )
        result = self.verify()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        # Neither-convention values still mismatch.
        run["failed"] = 999
        self.manifest_file.write_text(
            json.dumps(manifest), encoding="utf-8"
        )
        result = self.verify()
        self.assertEqual(result.returncode, 1)
        self.assertIn("tests.runs[gradle-jvm].failed", result.stdout)

    def test_junit_attribute_fallback_only_for_suites_without_testcases(self):
        run = self.junit_run(
            "<testsuites>"
            '<testsuite name="nodes" tests="50" failures="49">'
            '<testcase name="ok"/>'
            "</testsuite>"
            '<testsuite name="attrs" tests="2" failures="1" errors="1" skipped="0"/>'
            "</testsuites>"
        )
        self.assertEqual(
            run,
            {
                "name": "gradle-jvm",
                "total": 3,
                "passed": 1,
                "failed": 2,
                "errors": 1,
                "skipped": 0,
            },
        )

    def test_junit_inconsistent_attributes_never_negative_passed(self):
        # Attribute-fallback suite with internally inconsistent counters
        # (failures+errors+skipped > tests): passed clamps at 0, never negative.
        run = self.junit_run(
            "<testsuites>"
            '<testsuite name="attrs" tests="1" failures="1" errors="1" skipped="1"/>'
            "</testsuites>"
        )
        self.assertEqual(run["passed"], 0)
        self.assertGreaterEqual(run["passed"], 0)

    def test_manifest_identity_and_variant_fields(self):
        import re

        manifest = self.generate()
        gradle = (
            Path(__file__).resolve().parent.parent / "app" / "build.gradle.kts"
        ).read_text(encoding="utf-8")
        self.assertEqual(
            manifest["application"]["id"],
            re.search(r'applicationId\s*=\s*"([^"]+)"', gradle).group(1),
        )
        self.assertEqual(
            manifest["application"]["versionName"],
            re.search(r'versionName\s*=\s*"([^"]+)"', gradle).group(1),
        )
        self.assertEqual(
            manifest["application"]["versionCode"],
            int(re.search(r"versionCode\s*=\s*(\d+)", gradle).group(1)),
        )
        self.assertEqual(manifest["variant"], "release")

    def test_explicit_identity_args_override_parsed(self):
        manifest = self.generate(
            application_id="example.app",
            version_name="9.9",
            version_code=99,
            variant="debug",
        )
        self.assertEqual(
            manifest["application"],
            {"id": "example.app", "versionName": "9.9", "versionCode": 99},
        )
        self.assertEqual(manifest["variant"], "debug")

    def _fake_apksigner(self):
        fake = self.root / "fake-apksigner"
        fake.write_text(
            "#!/bin/sh\n"
            "echo 'Signer #1 certificate SHA-256 digest: AA:BB:CC:DD'\n"
            "echo 'Verified using v2 scheme (APK Signature Scheme v2): true'\n",
            encoding="utf-8",
        )
        fake.chmod(0o755)
        return fake

    def test_aab_upload_signer_is_recorded(self):
        keytool = shutil.which("keytool")
        jarsigner = shutil.which("jarsigner")
        self.assertTrue(keytool and jarsigner, "JDK keytool/jarsigner required")
        store = self.root / "upload.p12"
        password = "throwaway-password"
        made = subprocess.run(
            [keytool, "-genkeypair", "-alias", "upload", "-keyalg", "EC",
             "-validity", "2", "-dname", "CN=Throwaway", "-storetype", "PKCS12",
             "-keystore", str(store), "-storepass", password, "-keypass", password],
            capture_output=True, text=True,
        )
        self.assertEqual(made.returncode, 0, made.stdout + made.stderr)
        listed = subprocess.run(
            [keytool, "-list", "-v", "-alias", "upload", "-keystore", str(store),
             "-storepass", password], capture_output=True, text=True,
        )
        self.assertEqual(listed.returncode, 0, listed.stdout + listed.stderr)
        import re
        fingerprint = re.search(r"SHA256:\s*((?:[0-9A-Fa-f]{2}:?)+)",
                                listed.stdout + listed.stderr).group(1)
        signed = subprocess.run(
            [jarsigner, "-keystore", str(store), "-storepass", password,
             "-keypass", password, str(self.aab), "upload"],
            capture_output=True, text=True,
        )
        self.assertEqual(signed.returncode, 0, signed.stdout + signed.stderr)
        pin = re.sub(r"[^0-9a-fA-F]", "", fingerprint).lower()
        manifest = self.generate(env_extra={"EVIDENCE_UPLOAD_CERT_SHA256": fingerprint})
        signer = next(a["signer"] for a in manifest["artifacts"]
                      if a["name"] == self.aab.name)
        self.assertEqual(signer["kind"], "upload")
        self.assertEqual(signer["upload_cert_sha256"], pin)
        self.assertIsNone(signer["app_signing_cert_sha256"])

        wrong = "00" * 32
        self.generate(env_extra={"EVIDENCE_UPLOAD_CERT_SHA256": fingerprint})
        result = self.run_cli("verify", self.manifest_file, "--dist", self.dist,
                              "--test-results", self.results,
                              env_extra={"EVIDENCE_UPLOAD_CERT_SHA256": wrong})
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn(f"artifacts[{self.aab.name}].signer.upload_cert_sha256: "
                      f"manifest={pin} expected={wrong}", result.stdout)

    def test_signer_classification_test_signed_and_distribution(self):
        fake = self._fake_apksigner()
        manifest = self.generate(env_extra={"APKSIGNER": str(fake)})
        by_name = {a["name"]: a for a in manifest["artifacts"]}
        apk_signer = by_name["app-release-unsigned.apk"]["signer"]
        self.assertEqual(apk_signer["kind"], "test-signed")
        self.assertTrue(apk_signer["signed"])
        self.assertEqual(apk_signer["cert_sha256"], "aabbccdd")
        self.assertEqual(apk_signer["scheme_versions"], [2])
        # AABs keep the unsigned stub (apksigner does not verdict bundles).
        self.assertEqual(by_name["app-release.aab"]["signer"]["kind"], "unsigned")

        dist_manifest = self.generate(
            env_extra={
                "APKSIGNER": str(fake),
                "EVIDENCE_DISTRIBUTION_CERT_SHA256": "AA:BB:CC:DD",
            }
        )
        by_name = {a["name"]: a for a in dist_manifest["artifacts"]}
        self.assertEqual(
            by_name["app-release-unsigned.apk"]["signer"]["kind"], "distribution"
        )

    def test_tamper_detection_test_count_mismatch(self):
        self.snapshot()
        self.generate()
        manifest = json.loads(self.manifest_file.read_text(encoding="utf-8"))
        manifest["tests"]["runs"][0]["total"] += 1
        self.manifest_file.write_text(
            json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8"
        )
        result = self.verify()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("tests.runs[gradle-jvm].total", result.stdout)

    def test_tamper_detection_flipped_byte(self):
        self.snapshot()
        self.generate()
        data = bytearray(self.apk.read_bytes())
        data[len(data) // 2] ^= 0xFF
        self.apk.write_bytes(bytes(data))

        result = self.verify()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("MISMATCH", result.stdout)
        self.assertIn("app-release-unsigned.apk", result.stdout)
        self.assertIn("sha256", result.stdout)

    def test_commit_txt_mismatch_detected(self):
        self.snapshot()
        self.generate()
        (self.dist / "commit.txt").write_text(
            "f" * 40 + "\n", encoding="utf-8"
        )
        result = self.verify()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("source.commit", result.stdout)

    def test_missing_dist_and_test_results_generate_empty(self):
        self.snapshot()
        overrides = {
            "dist": self.root / "no-such-dist",
            "test_results": self.root / "no-such-results",
        }
        manifest = self.generate(**overrides)
        self.assertEqual(manifest["artifacts"], [])
        self.assertEqual(
            manifest["checksum_files"], {"SHA256SUMS": None, "commit.txt": None}
        )
        self.assertEqual(
            manifest["tests"]["runs"],
            [
                {
                    "name": "gradle-jvm",
                    "total": 0,
                    "passed": 0,
                    "failed": 0,
                    "errors": 0,
                    "skipped": 0,
                }
            ],
        )
        # And the empty manifest verifies against the same missing dirs.
        result = self.run_cli(
            "verify",
            self.manifest_file,
            "--dist",
            self.root / "no-such-dist",
            "--test-results",
            self.root / "no-such-results",
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def _write_inventory(self, verdict_ok=True, elf_ok=True, bundle_sha=None):
        inventory = {
            "bundle_sha256": bundle_sha or sha256_of(self.aab),
            "bundletool": {"version": "1.18.3", "sha256": "deadbeef"},
            "verdict_ok": verdict_ok,
            "verdict": "PASS_16K_BUNDLE" if verdict_ok else "FAIL_16K_BUNDLE",
            "graded_apks": 1,
            "skipped_apks": 1,
            "apks": [
                {
                    "name": "arm64.apks!splits/base-arm64_v8a.apk",
                    "sha256": "a" * 64,
                    "status": "graded",
                    "ok": verdict_ok,
                    "zipalign_ok": True,
                    "libraries": [
                        {
                            "path": "lib/arm64-v8a/libfoo.so",
                            "sha256": "b" * 64,
                            "zip_data_offset": 16384,
                            "elf_ok": elf_ok,
                            "relro_ok": True,
                        }
                    ],
                },
                {
                    "name": "arm64.apks!splits/base-en.apk",
                    "sha256": "c" * 64,
                    "status": "skipped_no_libs",
                    "ok": True,
                    "zipalign_ok": None,
                    "libraries": [],
                },
            ],
        }
        (self.dist / "split-inventory.json").write_text(
            json.dumps(inventory, sort_keys=True, indent=2) + "\n", encoding="utf-8"
        )
        return inventory

    def test_bundle_splits_pass_marks_matching_aab_native_gate(self):
        self.snapshot()
        inventory = self._write_inventory()
        manifest = self.generate()
        self.assertEqual(manifest["bundle_splits"], inventory)
        by_name = {a["name"]: a for a in manifest["artifacts"]}
        self.assertEqual(by_name["app-release.aab"]["native_gate"], "pass_16k_bundle")
        # The standalone APK is not the bundle the inventory hashes.
        self.assertEqual(
            by_name["app-release-unsigned.apk"]["native_gate"], "not_checked"
        )
        result = self.verify()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_bundle_splits_absent_keeps_not_checked(self):
        self.snapshot()
        manifest = self.generate()
        self.assertIsNone(manifest["bundle_splits"])
        for artifact in manifest["artifacts"]:
            self.assertEqual(artifact["native_gate"], "not_checked")
        result = self.verify()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_bundle_splits_failed_inventory_never_claims_pass(self):
        self.snapshot()
        self._write_inventory(verdict_ok=False)
        manifest = self.generate()
        self.assertIsNotNone(manifest["bundle_splits"])
        for artifact in manifest["artifacts"]:
            self.assertEqual(artifact["native_gate"], "not_checked")
        result = self.verify()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_bundle_splits_unbound_or_bad_lib_never_claims_pass(self):
        self.snapshot()
        self._write_inventory(bundle_sha="0" * 64)
        manifest = self.generate()
        for artifact in manifest["artifacts"]:
            self.assertEqual(artifact["native_gate"], "not_checked")

        self._write_inventory(elf_ok=False)
        manifest = self.generate()
        for artifact in manifest["artifacts"]:
            self.assertEqual(artifact["native_gate"], "not_checked")

    def test_bundle_splits_tamper_detected_by_verify(self):
        self.snapshot()
        self._write_inventory()
        self.generate()
        # Flip the recorded ELF verdict after generation: verify recomputes
        # both the section and the derived native_gate and must refuse.
        tampered = self._write_inventory(elf_ok=False)
        result = self.verify()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("bundle_splits", result.stdout)
        self.assertIsNotNone(tampered)

    def test_verify_unreadable_manifest_exits_2(self):
        result = self.run_cli(
            "verify",
            self.root / "missing-manifest.json",
            "--dist",
            self.dist,
            "--test-results",
            self.results,
        )
        self.assertEqual(result.returncode, 2)


if __name__ == "__main__":
    unittest.main()
