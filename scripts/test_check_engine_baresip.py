"""Tests for check_engine_baresip.py (#21 slice 1).

Hermetic: tempfile copies of the real settings, Gradle and sources are
mutated only inside the copy; the real tree is also checked read-only.
"""

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
CHK = HERE / "check_engine_baresip.py"
sys.path.insert(0, str(HERE))
import check_engine_baresip as eng  # noqa: E402

PORT = "engine-baresip/src/main/kotlin/org/evensteven/phone/sip/baresip/BaresipNativePort.kt"


def copy_tree(dest):
    dest = Path(dest)
    for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / rel, target)
    shutil.copytree(
        ROOT / "engine-baresip", dest / "engine-baresip",
        ignore=shutil.ignore_patterns("build"),
    )
    return dest


class EngineBaresipBoundary(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = copy_tree(self._tmp.name)

    def assert_problem(self, needle):
        found = eng.problems(self.root)
        self.assertTrue(found, "mutation must fail the checker")
        self.assertTrue(any(needle in p for p in found), found)

    def append(self, rel, text):
        p = self.root / rel
        p.write_text(p.read_text() + text)

    def test_real_tree_is_green(self):
        self.assertEqual(eng.problems(ROOT), [])

    def test_copied_tree_is_green(self):
        self.assertEqual(eng.problems(self.root), [])

    def test_cli_exit_zero_on_real_tree(self):
        r = subprocess.run(
            [sys.executable, "-B", str(CHK), "--root", str(ROOT)],
            capture_output=True, text=True,
        )
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("0 violation(s)", r.stdout)

    def test_android_import_fails(self):
        self.append(PORT, "\nimport android.content.Context\n")
        self.assert_problem("Android import")

    def test_engine_token_fails(self):
        self.append(PORT, "\n// see org.linphone.core.Factory\n")
        self.assert_problem("engine/native reference")

    def test_native_loading_fails(self):
        self.append(PORT, '\nval loaded = System.loadLibrary("baresip")\n')
        self.assert_problem("engine/native reference")

    def test_app_layer_import_fails(self):
        self.append(PORT, "\nimport org.evensteven.phone.telecom.CellularCallManager\n")
        self.assert_problem("app-layer import")

    def test_indented_android_import_fails(self):
        # ccpump #793 r2: indented imports are legal Kotlin and must not
        # evade the ^-anchored import guards.
        self.append(PORT, "\n\timport android.content.Context\n")
        self.assert_problem("Android import")

    def test_space_indented_app_layer_import_fails(self):
        self.append(PORT, "\n    import org.evensteven.phone.telecom.CellularCallManager\n")
        self.assert_problem("app-layer import")

    def test_indented_androidx_import_fails(self):
        self.append(PORT, "\n\timport androidx.compose.ui.Modifier\n")
        self.assert_problem("AndroidX import")

    def test_unwhitelisted_project_dependency_fails(self):
        self.append(
            "engine-baresip/build.gradle.kts",
            '\ndependencies {\n    implementation(project(":feature-api"))\n}\n',
        )
        self.assert_problem("not whitelisted")

    def test_missing_app_dependency_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace('implementation(project(":engine-baresip"))', "")
        )
        self.assert_problem(":engine-baresip")

    def test_missing_settings_include_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(p.read_text().replace('    include(":engine-baresip")\n', ""))
        self.assert_problem(":engine-baresip")

    def resurrect(self, rel, text):
        p = self.root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(text)

    def test_resurrected_interface_in_app_fails(self):
        self.resurrect(
            "app/src/main/java/org/evensteven/phone/sip/baresip/BaresipNativePort.kt",
            "package org.evensteven.phone.sip.baresip\n\ninterface BaresipNativePort\n",
        )
        self.assert_problem("moved type still declared in app")

    def test_resurrected_engine_in_app_fails(self):
        self.resurrect(
            "app/src/main/java/org/evensteven/phone/sip/baresip/BaresipSipEngine.kt",
            "package org.evensteven.phone.sip.baresip\n\nclass BaresipSipEngine\n",
        )
        self.assert_problem("moved type still declared in app")

    def test_missing_interface_in_module_fails(self):
        p = self.root / PORT
        p.write_text(p.read_text().replace("interface BaresipNativePort", "interface BaresipNativePortRemoved"))
        self.assert_problem("no longer declares")

    # --- issue #21 acceptance B regression shapes (scripts/check_engine_baresip.py) ---

    def test_system_load_call_in_module_kotlin_fails(self):
        self.append(PORT, '\nval l = System.load("/tmp/libbaresip.so")\n')
        self.assert_problem("System.load(")

    def test_system_load_library_not_matched_by_system_load_call(self):
        self.append(PORT, '\nval l = System.loadLibrary("baresip")\n')
        found = eng.problems(self.root)
        self.assertFalse(any("'System.load('" in p for p in found), found)

    def test_linphone_token_in_module_cpp_fails(self):
        leak = self.root / "engine-baresip/src/main/cpp/leak_probe.c"
        leak.write_text('#include <stdio.h>\n// org.linphone.core.Factory leak\n', encoding="utf-8")
        self.assert_problem("engine/native reference 'org.linphone'")

    def test_tutpro_token_in_module_cpp_header_fails(self):
        leak = self.root / "engine-baresip/src/main/cpp/leak_probe.h"
        leak.write_text('#include <com.tutpro.evil.h>\n', encoding="utf-8")
        self.assert_problem("engine/native reference 'com.tutpro'")

    def test_native_dsl_externalnativebuild_in_module_build_fails(self):
        b = self.root / "engine-baresip/build.gradle.kts"
        b.write_text(b.read_text(encoding="utf-8") + "\nexternalNativeBuild { cmake { } }\n", encoding="utf-8")
        self.assert_problem("native DSL 'externalNativeBuild'")

    def test_native_dsl_ndkbuild_in_module_build_fails(self):
        b = self.root / "engine-baresip/build.gradle.kts"
        b.write_text(b.read_text(encoding="utf-8") + "\nndkBuild { path = 'x' }\n", encoding="utf-8")
        self.assert_problem("native DSL 'ndkBuild'")

    def test_native_dsl_prefab_in_module_build_fails(self):
        b = self.root / "engine-baresip/build.gradle.kts"
        b.write_text(b.read_text(encoding="utf-8") + "\nprefab { }\n", encoding="utf-8")
        self.assert_problem("native DSL 'prefab'")


if __name__ == "__main__":
    unittest.main(verbosity=2)
