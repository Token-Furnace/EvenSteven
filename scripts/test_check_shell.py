"""Boundary tests for check_shell.py (synthetic, stdlib only)."""

import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
CHK = HERE / "check_shell.py"
A = 'xmlns:android="http://schemas.android.com/apk/res/android"'
PKG = "org.evensteven.phone"
SELF = PKG + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
ACT = (
    '<application><activity android:name="org.evensteven.shell.MainActivity"><intent-filter>'
    '<action android:name="android.intent.action.MAIN"/>'
    '<category android:name="android.intent.category.LAUNCHER"/></intent-filter></activity></application>'
)


def man(body, pkg=PKG):
    return f'<manifest {A} package="{pkg}">{body}</manifest>'


DECL = f'<permission android:name="{SELF}" android:protectionLevel="signature"/>'
USE = f'<uses-permission android:name="{SELF}"/>'
GOOD_DEPS = ":shell\n+--- project :shell-ui\n|    +--- project :shell-settings\n|    +--- project :core-model\n"


class ShellBoundaryTests(unittest.TestCase):
    def invoke(self, manifest=None, deps=GOOD_DEPS, apk_entries=None):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            (d / "deps.txt").write_text(deps)
            (d / "m.xml").write_text(
                manifest if manifest is not None else man(DECL + USE + ACT)
            )
            cmd = [
                sys.executable,
                str(CHK),
                "--deps",
                str(d / "deps.txt"),
                "--manifest",
                str(d / "m.xml"),
            ]
            if apk_entries is not None:
                p = d / "t.apk"
                with zipfile.ZipFile(p, "w") as z:
                    for n, data in apk_entries:
                        z.writestr(n, data)
                cmd += ["--apk", str(p)]
            r = subprocess.run(cmd, capture_output=True, text=True)
            return r.returncode, r.stdout + r.stderr

    def green(self, **kw):
        c, o = self.invoke(**kw)
        self.assertEqual(c, 0, o)

    def red(self, needle, **kw):
        c, o = self.invoke(**kw)
        self.assertEqual(c, 1, o)
        self.assertIn(needle, o)

    def test_clean_green(self):
        self.green()

    def test_gradle_configure_noise_green(self):
        # Gradle 8.14 prints "> Configure project :x" log lines into the
        # redirected deps report; they are not dependencies.
        self.green(
            deps="> Configure project :shell\n> Configure project :shell-ui\n"
            + GOOD_DEPS
        )

    def test_bad_package_red(self):
        self.red("package=", manifest=man(DECL + USE + ACT, pkg="com.evil"))

    def test_extra_permission_red(self):
        self.red(
            "INTERNET",
            manifest=man(
                DECL
                + USE
                + '<uses-permission android:name="android.permission.INTERNET"/>'
                + ACT
            ),
        )

    def test_self_without_decl_red(self):
        self.red("uses-permission", manifest=man(USE + ACT))

    def test_dangerous_self_red(self):
        self.red(
            "permission",
            manifest=man(
                f'<permission android:name="{SELF}" android:protectionLevel="dangerous"/>'
                + USE
                + ACT
            ),
        )

    def test_service_red(self):
        self.red(
            "service", manifest=man(DECL + USE + '<service android:name="x.Y"/>' + ACT)
        )

    def test_second_activity_red(self):
        self.red(
            "activity",
            manifest=man(DECL + USE + ACT + '<activity android:name=".Other"/>'),
        )

    def test_deps_feature_red(self):
        self.red("project :feature", deps=GOOD_DEPS + "+--- project :feature-api\n")

    def test_deps_aar_red(self):
        self.red(".aar", deps=GOOD_DEPS + "+--- com.x:bridge:1.0 (bridge.aar)\n")

    def test_apk_native_red(self):
        self.red(
            "native payload",
            apk_entries=[
                ("lib/arm64-v8a/liblinphone.so", b"x"),
                ("classes.dex", b"clean"),
            ],
        )

    def test_apk_dex_role_red(self):
        self.red(
            "RoleManager",
            apk_entries=[("classes.dex", b"Landroid/app/role/RoleManager;")],
        )

    def test_apk_asset_red(self):
        self.red(
            "asset payload",
            apk_entries=[("assets/payload.bin", b"x"), ("classes.dex", b"clean")],
        )

    def test_empty_graph(self):
        self.red("graph", deps="")

    def test_unknown_module(self):
        self.red("graph", deps=GOOD_DEPS + "+--- project :optional\n")

    def test_empty_zip(self):
        self.red("missing classes.dex", apk_entries=[])

    def test_missing_input_exit2(self):
        r = subprocess.run(
            [sys.executable, str(CHK), "--deps", "/nope", "--manifest", "/nope"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(r.returncode, 2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
