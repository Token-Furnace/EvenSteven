"""Tests for check_packaged_classes.py (#12 residual packaged-class guard).

Hermetic synthetic fixtures only: tiny zips are built in memory/temp dirs to
model an APK (classes*.dex), an AAB (base/dex, base/lib), an AAR (nested
classes.jar), a plain jar and a zip. No real APK/AAR is needed or built, and
no Gradle invocation happens here.
"""

import io
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

from check_packaged_classes import (
    ENGINE_CEILINGS,
    ENGINE_FAMILIES,
    InputError,
    check,
)

SCRIPT = Path(__file__).with_name("check_packaged_classes.py")


def nested_jar(entries):
    """Return the bytes of a jar containing entries {name: data}."""
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as archive:
        for name, data in entries.items():
            archive.writestr(name, data)
    return buffer.getvalue()


class PackagedClassGuardTests(unittest.TestCase):
    def make_artifact(self, entries, suffix=".jar"):
        """Write {entry_name: bytes} into a temp zip artifact."""
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        artifact = Path(directory.name) / ("artifact" + suffix)
        with zipfile.ZipFile(artifact, "w") as archive:
            for name, data in entries.items():
                archive.writestr(name, data)
        return artifact

    def run_cli(self, *args):
        return subprocess.run(
            [sys.executable, str(SCRIPT), *map(str, args)],
            capture_output=True, text=True, timeout=30,
        )

    # -- clean base artifacts ---------------------------------------------

    def test_clean_base_jar_listing_passes(self):
        artifact = self.make_artifact({
            "org/evensteven/shell/MainActivity.class": b"placeholder",
            "androidx/core/Foo.class": b"placeholder",
        })
        result = check(artifact)
        self.assertEqual([], result["violations"])
        for family in ENGINE_FAMILIES:
            self.assertEqual(0, result["families"][family]["total"])

    def test_cli_clean_artifact_exits_zero_with_counts_only(self):
        artifact = self.make_artifact({
            "org/evensteven/shell/MainActivity.class": b"placeholder",
        })
        run = self.run_cli(artifact)
        self.assertEqual(0, run.returncode, run.stdout + run.stderr)
        self.assertIn("packaged-class-guard: PASS", run.stdout)
        for family in ENGINE_FAMILIES:
            self.assertIn(f"{family}: 0", run.stdout)

    def test_clean_apk_dex_passes(self):
        artifact = self.make_artifact({
            "classes.dex": b"dex\n035\x00Lorg/evensteven/shell/MainActivity;",
            "classes2.dex": b"dex\n035\x00Landroidx/core/Foo;",
        }, suffix=".apk")
        result = check(artifact)
        self.assertEqual([], result["violations"])
        self.assertEqual(0, result["families"]["linphone"]["classes"])

    # -- smuggled engine classes ------------------------------------------

    def test_linphone_class_smuggled_in_fails(self):
        artifact = self.make_artifact({"org/linphone/core/Core.class": b"x"})
        result = check(artifact)
        self.assertEqual(1, result["families"]["linphone"]["classes"])
        self.assertTrue(result["families"]["linphone"]["over"])
        self.assertEqual(1, len(result["violations"]))
        self.assertIn("linphone", result["violations"][0])

    def test_cli_linphone_class_exits_one_with_category_reason(self):
        artifact = self.make_artifact({"org/linphone/core/Core.class": b"x"})
        run = self.run_cli(artifact)
        self.assertEqual(1, run.returncode, run.stdout + run.stderr)
        self.assertIn("VIOLATION linphone:", run.stdout)
        self.assertIn("org/linphone/core/", run.stdout)
        self.assertIn("packaged-class-guard: FAIL", run.stdout)
        # Package roots only: the engine class name itself is not dumped.
        self.assertNotIn("Core", run.stdout)

    def test_baresip_package_class_fails(self):
        artifact = self.make_artifact({
            "org/evensteven/phone/sip/baresip/BaresipSipEngine.class": b"x",
        })
        result = check(artifact)
        self.assertEqual(1, result["families"]["baresip"]["classes"])
        self.assertTrue(result["families"]["baresip"]["over"])
        self.assertIn("baresip", result["violations"][0])

    def test_baresip_native_payload_fails(self):
        artifact = self.make_artifact(
            {"lib/arm64-v8a/libbaresip.so": b"x"}, suffix=".apk")
        result = check(artifact)
        self.assertEqual(1, result["families"]["baresip"]["native"])
        self.assertTrue(result["families"]["baresip"]["over"])
        self.assertIn("native:libbaresip.so", result["violations"][0])

    def test_tailscale_bridge_class_in_nested_aar_jar_fails(self):
        artifact = self.make_artifact({
            "classes.jar": nested_jar({
                "org/evensteven/tsbridge/Tsbridge.class": b"x",
                "org/evensteven/tsbridge/StatusCallback.class": b"x",
            }),
            "AndroidManifest.xml": b"<manifest/>",
        }, suffix=".aar")
        result = check(artifact)
        self.assertEqual(2, result["families"]["tailscale-bridge"]["classes"])
        self.assertTrue(result["families"]["tailscale-bridge"]["over"])
        self.assertIn("tailscale-bridge", result["violations"][0])

    def test_apk_dex_engine_descriptor_fails(self):
        artifact = self.make_artifact({
            "classes.dex": b"dex\n035\x00Lorg/linphone/core/Core;",
        }, suffix=".apk")
        result = check(artifact)
        self.assertEqual(1, result["families"]["linphone"]["classes"])
        self.assertTrue(result["violations"])

    def test_apk_dex_counts_distinct_descriptors_once(self):
        dex = (b"Lorg/linphone/core/Core; padding Lorg/linphone/core/Core; "
               b"Lorg/linphone/core/Call;")
        artifact = self.make_artifact({"classes.dex": dex}, suffix=".apk")
        result = check(artifact)
        self.assertEqual(2, result["families"]["linphone"]["classes"])

    def test_aab_style_base_prefix_detected(self):
        artifact = self.make_artifact({
            "base/dex/classes.dex": b"Lorg/evensteven/tsbridge/Tsbridge;",
            "base/lib/arm64-v8a/libbaresip.so": b"x",
        }, suffix=".aab")
        result = check(artifact)
        self.assertEqual(1, result["families"]["tailscale-bridge"]["classes"])
        self.assertEqual(1, result["families"]["baresip"]["native"])
        self.assertEqual(2, len(result["violations"]))

    # -- ceiling boundaries and allowlist ---------------------------------

    def test_default_ceiling_is_zero(self):
        for family in ENGINE_FAMILIES:
            self.assertEqual(0, ENGINE_CEILINGS[family])

    def test_ceiling_boundary_exact_passes_one_over_fails(self):
        one = self.make_artifact({"org/linphone/core/Core.class": b"x"})
        self.assertEqual([], check(one, ceilings={"linphone": 1})["violations"])
        two = self.make_artifact({
            "org/linphone/core/Core.class": b"x",
            "org/linphone/core/Call.class": b"x",
        })
        result = check(two, ceilings={"linphone": 1})
        self.assertEqual(2, result["families"]["linphone"]["total"])
        self.assertTrue(result["families"]["linphone"]["over"])
        self.assertTrue(result["violations"])

    def test_allowlist_exempts_matching_root_only(self):
        artifact = self.make_artifact({
            "org/linphone/mediastream/Shared.class": b"x",
            "org/linphone/core/Core.class": b"x",
        })
        result = check(artifact, allow={
            "linphone": ("org/linphone/mediastream/",)})
        self.assertEqual(1, result["families"]["linphone"]["total"])
        self.assertTrue(result["violations"])
        self.assertIn("org/linphone/core/", result["violations"][0])

    def test_allowlist_matches_dex_descriptor_path_form(self):
        # ccpump #813 c2-r1 defect 4: --allow path prefixes must also match
        # DEX descriptors (Lorg/...; form).
        artifact = self.make_artifact({
            "org/linphone/core/Core.class": b"x",
            "classes.dex": b"Lorg/evensteven/smsinbound/Bar;",
        })
        result = check(artifact, allow={
            "smsinbound": ("org/evensteven/smsinbound/",)})
        self.assertEqual(0, result["families"]["smsinbound"]["total"])

    def test_cli_ceiling_override(self):
        artifact = self.make_artifact({"org/linphone/core/Core.class": b"x"})
        self.assertEqual(1, self.run_cli(artifact).returncode)
        run = self.run_cli("--ceiling", "linphone=1", artifact)
        self.assertEqual(0, run.returncode, run.stdout + run.stderr)

    # -- graceful input errors: exit 2, never a fake pass -----------------

    def test_empty_zip_fails_gracefully(self):
        artifact = self.make_artifact({})
        with self.assertRaisesRegex(InputError, "no class entries"):
            check(artifact)
        run = self.run_cli(artifact)
        self.assertEqual(2, run.returncode, run.stdout + run.stderr)
        self.assertIn("no class entries", run.stderr)
        self.assertNotIn("Traceback", run.stderr)

    def test_non_zip_input_errors_cleanly(self):
        with tempfile.TemporaryDirectory() as directory:
            artifact = Path(directory) / "notes.txt"
            artifact.write_text("not a zip")
            with self.assertRaisesRegex(InputError, "not a readable zip"):
                check(artifact)
            run = self.run_cli(artifact)
        self.assertEqual(2, run.returncode, run.stdout + run.stderr)
        self.assertIn("not a readable zip", run.stderr)
        self.assertNotIn("Traceback", run.stderr)

    def test_missing_artifact_exits_two(self):
        run = self.run_cli("does-not-exist.apk")
        self.assertEqual(2, run.returncode, run.stdout + run.stderr)
        self.assertIn("artifact not found", run.stderr)
        self.assertNotIn("Traceback", run.stderr)

    def test_unreadable_nested_jar_errors_cleanly(self):
        artifact = self.make_artifact({"classes.jar": b"not a zip"},
                                      suffix=".aar")
        with self.assertRaisesRegex(InputError, "unreadable nested jar"):
            check(artifact)
        run = self.run_cli(artifact)
        self.assertEqual(2, run.returncode, run.stdout + run.stderr)
        self.assertNotIn("Traceback", run.stderr)

    def test_cli_bad_ceiling_is_input_error(self):
        artifact = self.make_artifact({"androidx/Foo.class": b"x"})
        for bad in ("linphone=two", "nope=1", "linphone=-1"):
            with self.subTest(value=bad):
                run = self.run_cli("--ceiling", bad, artifact)
                self.assertEqual(2, run.returncode,
                                 run.stdout + run.stderr)

    # -- output privacy and multi-artifact behavior -----------------------

    def test_output_does_not_dump_clean_class_names(self):
        artifact = self.make_artifact({
            "org/evensteven/private/UserSecret.class": b"x",
            "androidx/core/Visible.class": b"x",
        })
        run = self.run_cli(artifact)
        self.assertEqual(0, run.returncode, run.stdout + run.stderr)
        output = run.stdout + run.stderr
        for leaked in ("UserSecret", "Visible", "org/evensteven/private"):
            self.assertNotIn(leaked, output)

    def test_cli_mixed_artifacts_any_offender_fails(self):
        clean = self.make_artifact({"androidx/Foo.class": b"x"})
        dirty = self.make_artifact({"org/linphone/Core.class": b"x"})
        run = self.run_cli(clean, dirty)
        self.assertEqual(1, run.returncode, run.stdout + run.stderr)
        self.assertIn("VIOLATION linphone:", run.stdout)


if __name__ == "__main__":
    unittest.main()
