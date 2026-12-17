import tempfile
import textwrap
import unittest
from pathlib import Path

from check_shell_graph import check


def write(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(textwrap.dedent(content), encoding="utf-8")


def make_tree(root: Path, *, settings: str | None = None, shell: str | None = None,
              shell_ui: str | None = None, shell_settings: str | None = None) -> None:
    write(
        root / "settings.gradle.kts",
        settings
        if settings is not None
        else """
        rootProject.name = "EvenSteven"
        include(":shell", ":shell-ui", ":shell-settings", ":core-model")
        if (!providers.gradleProperty("shellOnly").isPresent) {
            include(":app", ":feature-api", ":screening-core")
            include(":sms-persistence", ":sms-provider", ":sms-inbound")
        }
        """,
    )
    write(
        root / "shell/build.gradle.kts",
        shell
        if shell is not None
        else """
        plugins { id("com.android.application") }
        dependencies {
            implementation(project(":shell-ui"))
            implementation(libs.androidx.core.ktx)
        }
        """,
    )
    write(
        root / "shell-ui/build.gradle.kts",
        shell_ui
        if shell_ui is not None
        else """
        plugins { id("com.android.library") }
        dependencies {
            api(project(":shell-settings"))
            implementation(libs.androidx.core.ktx)
        }
        """,
    )
    write(
        root / "shell-settings/build.gradle.kts",
        shell_settings
        if shell_settings is not None
        else """
        plugins { id("com.android.library") }
        dependencies {
            testImplementation(libs.junit)
        }
        """,
    )


class ShellGraphCheckTests(unittest.TestCase):
    def check_tree(self, **kwargs):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            make_tree(root, **kwargs)
            return check(root)

    def test_clean_mini_tree_passes(self):
        self.assertEqual([], self.check_tree())

    def test_shell_ui_project_app_fails(self):
        findings = self.check_tree(
            shell_ui="""
            plugins { id("com.android.library") }
            dependencies {
                implementation(project(":shell-settings"))
                implementation(project(":app"))
            }
            """
        )
        self.assertTrue(
            any("shell-graph-dependency" in f and "shell-ui/build.gradle.kts" in f and ":app" in f for f in findings),
            findings,
        )

    def test_shell_settings_sms_project_fails(self):
        findings = self.check_tree(
            shell_settings="""
            plugins { id("com.android.library") }
            dependencies {
                implementation(project(":sms-provider"))
            }
            """
        )
        self.assertTrue(
            any("shell-graph-dependency" in f and ":sms-provider" in f for f in findings),
            findings,
        )

    def test_linphone_coordinate_fails(self):
        findings = self.check_tree(
            shell="""
            plugins { id("com.android.application") }
            dependencies {
                implementation(project(":shell-ui"))
                implementation("org.linphone:linphone-sdk-android:5.4.0")
            }
            """
        )
        self.assertTrue(
            any("shell-graph-dependency" in f and "org.linphone" in f.lower() for f in findings),
            findings,
        )

    def test_libbaresip_token_fails(self):
        findings = self.check_tree(
            shell_ui="""
            plugins { id("com.android.library") }
            dependencies {
                implementation(project(":shell-settings"))
                implementation(files("libs/libbaresip.aar"))
            }
            """
        )
        self.assertTrue(
            any("shell-graph-dependency" in f and "libbaresip" in f for f in findings),
            findings,
        )

    def test_missing_shell_only_conditional_fails(self):
        findings = self.check_tree(
            settings="""
            rootProject.name = "EvenSteven"
            include(":shell", ":shell-ui", ":shell-settings", ":core-model")
            include(":app", ":feature-api", ":screening-core")
            include(":sms-persistence", ":sms-provider", ":sms-inbound")
            """
        )
        self.assertTrue(
            any("shell-graph-settings" in f and "shellOnly" in f for f in findings),
            findings,
        )

    def test_shell_only_guard_without_includes_fails(self):
        findings = self.check_tree(
            settings="""
            rootProject.name = "EvenSteven"
            include(":shell", ":shell-ui", ":shell-settings", ":core-model")
            if (!providers.gradleProperty("shellOnly").isPresent) {
                // modules moved elsewhere
            }
            """
        )
        self.assertTrue(any("shell-graph-settings" in f for f in findings), findings)

    def test_comments_do_not_trigger(self):
        findings = self.check_tree(
            shell_ui="""
            plugins { id("com.android.library") }
            dependencies {
                api(project(":shell-settings"))
                // implementation(project(":app"))
                /* implementation("org.linphone:linphone-sdk-android:5.4.0") */
            }
            """,
            settings="""
            rootProject.name = "EvenSteven"
            include(":shell", ":shell-ui", ":shell-settings", ":core-model")
            // keep non-shell modules conditional
            if (!providers.gradleProperty("shellOnly").isPresent) {
                include(":app", ":feature-api", ":screening-core")
                include(":sms-persistence", ":sms-provider", ":sms-inbound")
            }
            """,
        )
        self.assertEqual([], findings)

    def test_feature_api_project_fails(self):
        findings = self.check_tree(
            shell="""
            plugins { id("com.android.application") }
            dependencies {
                implementation(project(":shell-ui"))
                implementation(project(":feature-api"))
            }
            """
        )
        self.assertTrue(any("shell-graph-dependency" in f and ":feature-api" in f for f in findings), findings)


if __name__ == "__main__":
    unittest.main()
