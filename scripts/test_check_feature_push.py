"""Tests for check_feature_push.py (#19 slice).

Hermetic: tempfile copies of the real settings, Gradle files and sources
are mutated only inside the copy; the real tree is also checked read-only.
"""

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
CHK = HERE / "check_feature_push.py"
sys.path.insert(0, str(HERE))
import check_feature_push as core  # noqa: E402

CRYPTO = "feature-push/src/main/kotlin/org/evensteven/phone/push/WebPushCrypto.kt"
NTFY = "feature-push/src/main/kotlin/org/evensteven/phone/push/DirectNtfyClient.kt"
MODELS = "feature-push/src/main/kotlin/org/evensteven/phone/push/PushModels.kt"
PROTOCOL = "feature-push-android/src/main/java/org/evensteven/phone/push/UnifiedPushProtocol.kt"


def copy_tree(dest):
    dest = Path(dest)
    for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / rel, target)
    shutil.copytree(
        ROOT / "feature-push", dest / "feature-push",
        ignore=shutil.ignore_patterns("build"),
    )
    shutil.copytree(
        ROOT / "app/src/main/java/org/evensteven/phone/push",
        dest / "app/src/main/java/org/evensteven/phone/push",
    )
    shutil.copytree(
        ROOT / "feature-push-android", dest / "feature-push-android",
        ignore=shutil.ignore_patterns("build"),
    )
    return dest


class FeaturePushBoundary(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = copy_tree(self._tmp.name)

    def assert_problem(self, needle):
        found = core.problems(self.root)
        self.assertTrue(found, "mutation must fail the checker")
        self.assertTrue(any(needle in p for p in found), found)

    def append(self, rel, text):
        p = self.root / rel
        p.write_text(p.read_text() + text)

    def test_real_tree_is_green(self):
        self.assertEqual(core.problems(ROOT), [])

    def test_copied_tree_is_green(self):
        self.assertEqual(core.problems(self.root), [])

    def test_cli_exit_zero_on_real_tree(self):
        r = subprocess.run(
            [sys.executable, "-B", str(CHK), str(ROOT)],
            capture_output=True, text=True,
        )
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("0 violation(s)", r.stdout)

    def test_android_import_fails(self):
        self.append(CRYPTO, "\nimport android.content.Context\n")
        self.assert_problem("forbidden import")

    def test_org_json_import_fails(self):
        self.append(CRYPTO, "\nimport org.json.JSONObject\n")
        self.assert_problem("forbidden import")

    def test_app_layer_import_fails(self):
        self.append(CRYPTO, "\nimport org.evensteven.phone.data.SipAccountRepository\n")
        self.assert_problem("forbidden import")

    def test_project_dependency_fails(self):
        self.append(
            "feature-push/build.gradle.kts",
            '\ndependencies {\n    implementation(project(":feature-api"))\n}\n',
        )
        self.assert_problem("project(")

    def test_android_library_plugin_fails(self):
        p = self.root / "feature-push/build.gradle.kts"
        p.write_text(p.read_text().replace("`java-library`", "`com.android.library`"))
        self.assert_problem("build shape")

    def test_missing_app_dependency_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace('implementation(project(":feature-push"))', "")
        )
        self.assert_problem("app dependency")

    def test_missing_settings_include_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(p.read_text().replace('include(":feature-push")\n', ""))
        self.assert_problem(":feature-push")

    def test_org_json_as_implementation_fails(self):
        self.append(
            "feature-push/build.gradle.kts",
            '\ndependencies {\n    implementation("org.json:json:20240303")\n}\n',
        )
        self.assert_problem("compileOnly")

    def test_resurrected_ntfy_client_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/push/DirectNtfyClient.kt"
        p.write_text("package org.evensteven.phone.push\n")
        self.assert_problem("moved file still in app")

    def test_resurrected_moved_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/push/WebPushCrypto.kt"
        p.write_text("package org.evensteven.phone.push\n")
        self.assert_problem("moved file still in app")

    def test_resurrected_protocol_in_app_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/push/UnifiedPushProtocol.kt"
        p.write_text("package org.evensteven.phone.push\n")
        self.assert_problem("belongs to :feature-push-android")

    def test_androidx_import_in_models_fails(self):
        self.append(MODELS, "\nimport androidx.compose.runtime.Immutable\n")
        self.assert_problem("forbidden import")

    def test_resurrected_models_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/push/PushModels.kt"
        p.write_text("package org.evensteven.phone.push\n")
        self.assert_problem("moved file still in app")

    def test_const_delegation_pin_fails(self):
        p = self.root / PROTOCOL
        p.write_text(
            p.read_text().replace(
                "UnifiedPushConstants.ACTION_MESSAGE",
                '"org.unifiedpush.android.connector.MESSAGE"',
            )
        )
        self.assert_problem("const delegation pin")


if __name__ == "__main__":
    unittest.main()
