#!/usr/bin/env python3
"""Offline tests for the tsbridge-presence DEX floor in
scripts/check-distribution.sh (issue #24 F3).

Scope is intentionally narrowed to tsbridge presence only, in both
variants. There is deliberately no gms/firebase substring floor: the
real prebuilt Linphone AAR dex legitimately contains
Lcom/google/android/gms/ and Lcom/google/firebase/ refs (compiled in
despite Gradle excludes), so such a floor would fail the F-Droid smoke
that reuses that prebuilt-AAR dex. Mitigation for GMS/Firebase is the
recipe source-strip (pinned by fdroid_checks recipe_firebase_stripped)
plus Gradle excludes, not dex scanning.

Run from repo root:  python3 -m unittest discover -s scripts -p 'test_check_distribution_dex.py'
(or)                  python3 scripts/test_check_distribution_dex.py

Synthetic APKs only: fake classes*.dex bytes (the script substring-scans raw
dex, so marker bytes are the input it actually consumes) plus minimal ELF64
headers for the arm64 libs, reusing the builder pattern from
test_verify_16k_apk.py so the real scripts/verify-16k-apk.py grading still runs.
Limitation: `zipalign` is stubbed (a no-op executable under a fake
ANDROID_HOME) because the script requires the SDK binary; its -P 16 alignment
verdict is therefore not exercised here — real APKs in android-ci.yml cover
that step. The DEX assertions under test run before the zipalign step and are
not stubbed: failure cases assert on their exact stderr messages.
"""

import os
import stat
import struct
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPT = ROOT / "scripts" / "check-distribution.sh"

TSBRIDGE = b"Lorg/evensteven/tsbridge/BundledTailnetBridge;"
CLEAN_CLASS = b"Lorg/evensteven/phone/EvenStevenApp;"
MISSING_TSBRIDGE_MSG = (
    "Missing embedded Tailscale bridge (org.evensteven.tsbridge) classes"
)


def elf64_aarch64():
    """Minimal graded ELF64-LE AArch64 ET_DYN: one 16 KiB-aligned PT_LOAD."""
    buf = bytearray(64 + 56)
    buf[:4] = b"\x7fELF"
    buf[4], buf[5], buf[6] = 2, 1, 1
    struct.pack_into("<HHIQQQIHHHHHH", buf, 16, 3, 183, 1, 0, 64, 0, 0, 64, 56, 1, 0, 0, 0)
    struct.pack_into("<IIQQQQQQ", buf, 64, 1, 4, 0, 0, 0, 0x4000, 0x4000, 16384)
    return bytes(buf).ljust(0x4000, b"\0")


class TestCheckDistributionDex(unittest.TestCase):
    def setUp(self):
        self._t = tempfile.TemporaryDirectory()
        self.tmp = Path(self._t.name)
        self.addCleanup(self._t.cleanup)
        # Fake SDK: script does `find $ANDROID_HOME/build-tools -name zipalign`.
        bt = self.tmp / "sdk" / "build-tools" / "35.0.0"
        bt.mkdir(parents=True)
        stub = bt / "zipalign"
        stub.write_text("#!/bin/sh\nexit 0\n")
        stub.chmod(stub.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)
        self.env = {**os.environ, "ANDROID_HOME": str(self.tmp / "sdk")}

    def _apk(self, variant, dex_entries, gojni=True):
        """dex_entries: {entry_name: bytes}. Lib entries satisfy the script's
        other floors minimally (arm64 libs graded by verify-16k-apk.py;
        armeabi-v7a entries are name-only there as --abi is arm64-v8a)."""
        path = self.tmp / f"{variant}.apk"
        elf = elf64_aarch64()
        entries = {
            "lib/arm64-v8a/liblinphone.so": elf,
            "lib/arm64-v8a/libevensteven_codecs.so": elf,
            "lib/armeabi-v7a/liblinphone.so": b"",
        }
        if gojni:
            entries["lib/arm64-v8a/libgojni.so"] = elf
            entries["lib/armeabi-v7a/libgojni.so"] = b""
        if variant == "standard":
            entries["lib/arm64-v8a/libmsamr.so"] = elf
            entries["lib/armeabi-v7a/libmsamr.so"] = b""
            entries["lib/arm64-v8a/libmsbcg729.so"] = elf
            entries["lib/armeabi-v7a/libmsbcg729.so"] = b""
        entries.update(dex_entries)
        with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            for name, data in entries.items():
                zf.writestr(name, data)
        return path

    def _run(self, variant, dex_entries, gojni=True, env_extra=None):
        apk = self._apk(variant, dex_entries, gojni=gojni)
        env = {**self.env, **(env_extra or {})}
        return subprocess.run(
            ["bash", str(SCRIPT), str(apk), variant],
            cwd=ROOT, env=env, capture_output=True, text=True, timeout=60,
        )

    def test_standard_with_tsbridge_passes(self):
        r = self._run("standard", {"classes.dex": CLEAN_CLASS + TSBRIDGE})
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_standard_missing_tsbridge_rejected(self):
        r = self._run("standard", {"classes.dex": CLEAN_CLASS})
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn(MISSING_TSBRIDGE_MSG, r.stderr)

    def test_fdroid_with_tsbridge_passes(self):
        r = self._run("fdroid", {"classes.dex": CLEAN_CLASS + TSBRIDGE})
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_fdroid_missing_tsbridge_rejected(self):
        r = self._run("fdroid", {"classes.dex": CLEAN_CLASS})
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn(MISSING_TSBRIDGE_MSG, r.stderr)

    def test_aarless_standard_without_gojni_or_tsbridge_passes(self):
        r = self._run("standard", {"classes.dex": CLEAN_CLASS}, gojni=False,
                      env_extra={"WITHOUT_EMBEDDED_TAILSCALE": "true"})
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_aarless_rejects_gojni_present(self):
        r = self._run("standard", {"classes.dex": CLEAN_CLASS}, gojni=True,
                      env_extra={"WITHOUT_EMBEDDED_TAILSCALE": "true"})
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("Unexpected libgojni.so in AAR-less build", r.stderr)

    def test_aarless_rejects_tsbridge_dex(self):
        r = self._run("fdroid", {"classes.dex": CLEAN_CLASS + TSBRIDGE},
                      gojni=False,
                      env_extra={"WITHOUT_EMBEDDED_TAILSCALE": "true"})
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("Unexpected embedded Tailscale bridge", r.stderr)

    def test_aarless_invalid_env_value_exit2(self):
        r = self._run("standard", {"classes.dex": CLEAN_CLASS + TSBRIDGE},
                      env_extra={"WITHOUT_EMBEDDED_TAILSCALE": "yes"})
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)

    def test_tsbridge_only_in_secondary_dex_passes(self):
        # tsbridge only in classes2.dex -> pass (secondary dex scanned).
        r = self._run(
            "fdroid", {"classes.dex": CLEAN_CLASS, "classes2.dex": TSBRIDGE}
        )
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_software_video_override_rejected(self):
        dex = CLEAN_CLASS + TSBRIDGE + b"debug.evensteven.video.allow_sw"
        r = self._run("standard", {"classes.dex": dex})
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("software video override", r.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
