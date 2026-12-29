"""Focused tests for normal and F-Droid source-built #831 patch modes."""

import importlib.util
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path
from types import SimpleNamespace

ROOT = Path(__file__).resolve().parent.parent
SCRIPT = ROOT / "linphone-patch/build-linphone-aar.py"
spec = importlib.util.spec_from_file_location("linphone_aar_patch", SCRIPT)
patch = importlib.util.module_from_spec(spec)
spec.loader.exec_module(patch)


def compile_config(source, folder):
    folder.mkdir()
    java = folder / "BuildConfig.java"
    java.write_text(source)
    out = folder / "classes"
    result = subprocess.run(["javac", "--release=17", "-d", str(out), str(java)], capture_output=True, text=True)
    if result.returncode:
        raise AssertionError(result.stderr)
    return (out / "org/linphone/core/BuildConfig.class").read_bytes()


class LinphonePatchModeTests(unittest.TestCase):
    def test_source_mode_requires_built_in_g729_for_both_recipe_abis(self):
        codec = b"\x7fELFms_bcg729_enc_desc ms_bcg729_dec_desc bcg729Encoder bcg729Decoder"
        complete = [
            (SimpleNamespace(filename=f"jni/{abi}/{name}"), payload)
            for abi in ("arm64-v8a", "armeabi-v7a")
            for name, payload in (("liblinphone.so", b"\x7fELFfixture"),
                                  ("libmediastreamer2.so", codec))
        ]
        patch.check_source_built_g729_entries(complete)
        with self.assertRaises(SystemExit):
            patch.check_source_built_g729_entries(complete[:3])
        with self.assertRaises(SystemExit):
            patch.check_source_built_g729_entries([
                (complete[0][0], b"not an ELF"), *complete[1:]
            ])
        with self.assertRaisesRegex(SystemExit, "lacks built-in G.729 codec markers"):
            patch.check_source_built_g729_entries([
                *complete[:3], (complete[3][0], b"\x7fELFno codec")
            ])

    def test_normal_adds_g729_and_source_mode_keeps_static_codec_config(self):
        source = patch.BUILD_CONFIG_SOURCE.read_text()
        no_g729 = source.replace('        "libmsbcg729.so",\n', "")
        self.assertNotEqual(source, no_g729)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            classes = root / "classes.jar"
            with zipfile.ZipFile(classes, "w"):
                pass
            prebuilt = compile_config(no_g729, root / "prebuilt")
            normal_dir = root / "normal"
            normal_dir.mkdir()
            normal = patch.build_config_class(normal_dir, classes, prebuilt)
            self.assertNotEqual(normal, prebuilt)
            self.assertIn(b"libmsbcg729.so", normal)
            source_mode_dir = root / "source-mode"
            source_mode_dir.mkdir()
            kept = patch.build_config_class(source_mode_dir, classes, prebuilt, True)
            self.assertEqual(kept, prebuilt)
            normal_reject_dir = root / "normal-reject"
            normal_reject_dir.mkdir()
            with self.assertRaises(SystemExit):
                patch.build_config_class(normal_reject_dir, classes, normal)

    def test_source_mode_rejects_plugin_that_would_be_loaded_twice(self):
        source = patch.BUILD_CONFIG_SOURCE.read_text()
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            classes = root / "classes.jar"
            with zipfile.ZipFile(classes, "w"):
                pass
            upstream = compile_config(source, root / "with-plugin")
            reject_dir = root / "reject"
            reject_dir.mkdir()
            with self.assertRaisesRegex(SystemExit, "loads a G.729 plugin"):
                patch.build_config_class(reject_dir, classes, upstream, True)

    def test_cli_requires_source_digest_and_keeps_normal_hash_pin(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            upstream = root / "unknown.aar"
            upstream.write_bytes(b"not an AAR")
            android_jar = root / "android.jar"
            android_jar.write_bytes(b"fixture")
            output = root / "patched.aar"
            base = [
                "python3", str(SCRIPT), "--upstream", str(upstream),
                "--android-jar", str(android_jar), "--output", str(output),
            ]
            missing_digest = subprocess.run(base + ["--source-built"], capture_output=True, text=True)
            self.assertNotEqual(missing_digest.returncode, 0)
            self.assertIn("requires --expected-sha256", missing_digest.stderr)

            unpinned = subprocess.run(base, capture_output=True, text=True)
            self.assertNotEqual(unpinned.returncode, 0)
            self.assertIn("not the pinned artifact", unpinned.stderr)

            digest = patch.sha256(upstream)
            wrong_digest = "0" * 64
            self.assertNotEqual(digest, wrong_digest)
            wrong_pin = subprocess.run(
                base + ["--source-built", "--expected-sha256", wrong_digest],
                capture_output=True, text=True,
            )
            self.assertNotEqual(wrong_pin.returncode, 0)
            self.assertIn("source-built AAR digest mismatch", wrong_pin.stderr)

            structural = subprocess.run(
                base + ["--source-built", "--expected-sha256", digest],
                capture_output=True, text=True,
            )
            self.assertNotEqual(structural.returncode, 0)
            self.assertIn("File is not a zip file", structural.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
