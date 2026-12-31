"""F-Droid recipe/CI validator tests. Synthetic mutated trees in tmp only."""

import json
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
REAL = ROOT
sys.path.insert(0, str(ROOT / "scripts"))
from fdroid_checks import validate


def make_tree(dst):
    dst = Path(dst)
    for sub, src in [
        ("fdroid", REAL / "fdroid/org.evensteven.phone.yml"),
        ("app", REAL / "app/build.gradle.kts"),
        ("engine-linphone", REAL / "engine-linphone/build.gradle.kts"),
        ("gradle", REAL / "gradle/libs.versions.toml"),
        ("tailscale-bridge", REAL / "tailscale-bridge/go.mod"),
        (".github/workflows", REAL / ".github/workflows/android-ci.yml"),
        ("scripts", REAL / "scripts/build-tailscale-bridge.sh"),
        ("linphone-patch/msbcg729", REAL / "linphone-patch/msbcg729/g729-payload-guard.patch"),
    ]:
        (dst / sub).mkdir(parents=True, exist_ok=True)
        shutil.copy(src, dst / sub / src.name)
    shutil.copy(REAL / "LICENSE", dst / "LICENSE")
    # Synthetic minimal fixtures (real expected lines only) for F1 checks.
    (dst / "settings.gradle.kts").write_text(
        "// synthetic fixture: minimal real settings lines for F1 checks\n"
        "dependencyResolutionManagement {\n"
        "    repositories {\n"
        "        maven {\n"
        '            url = uri("https://download.linphone.org/maven_repository/")\n'
        "        }\n"
        "    }\n"
        "}\n"
    )
    (dst / "app/src/main").mkdir(parents=True, exist_ok=True)
    (dst / "app/src/main/AndroidManifest.xml").write_text(
        "<!-- synthetic fixture: minimal real manifest lines for F1 checks -->\n"
        "<manifest>\n"
        "    <application>\n"
        "        <service\n"
        '            android:name="org.linphone.core.tools.firebase.FirebaseMessaging"\n'
        '            tools:node="remove" />\n'
        "    </application>\n"
        "</manifest>\n"
    )
    return dst


class Case(unittest.TestCase):
    def setUp(self):
        self._t = tempfile.TemporaryDirectory()
        self.root = make_tree(Path(self._t.name) / "co")

    def tearDown(self):
        self._t.cleanup()

    def mutate(self, rel, old, new, count=1):
        p = self.root / rel
        t = p.read_text()
        assert old in t, (rel, old)
        p.write_text(t.replace(old, new, count))
        return p

    def fails(self, name):
        r = validate(self.root)
        self.assertEqual(r["verdict"], "FAIL", r)
        self.assertTrue(
            any(c["check"] == name and not c["ok"] for c in r["checks"]), r["checks"]
        )
        return r


class PositiveTests(Case):
    def test_real_checkout_ready_with_disable_warning(self):
        r = validate(REAL)
        self.assertEqual(r["verdict"], "READY", [c for c in r["checks"] if not c["ok"]])
        self.assertTrue(any(w.startswith("build_disabled:") for w in r["warnings"]))

        self.assertEqual(r["application_id"], "org.evensteven.phone")

    def test_copied_tree_ready(self):
        self.assertEqual(validate(self.root)["verdict"], "READY")

    def test_cli_exit_codes(self):
        ok = subprocess.run(
            [
                sys.executable,
                "-B",
                str(ROOT / "scripts/fdroid_checks.py"),
                str(self.root),
            ],
            capture_output=True,
            text=True,
        )
        self.assertEqual(ok.returncode, 0, ok.stderr)
        json.loads(ok.stdout)

    def test_recipe_maven_redirect_keeps_group_filter(self):
        recipe = (REAL / "fdroid/org.evensteven.phone.yml").read_text()
        lines = recipe.splitlines()
        index = next(i for i, line in enumerate(lines)
                     if line.startswith("      - sed -i '/^        maven {$/"))
        command = lines[index][8:] + " " + lines[index + 1].strip()
        prefix = "sed -i '"
        suffix = "' ../settings.gradle.kts"
        self.assertTrue(command.startswith(prefix) and command.endswith(suffix), command)
        expression = command[len(prefix) : -len(suffix)]
        original = (REAL / "settings.gradle.kts").read_text()

        def transformed(sed_expression):
            result = subprocess.run(
                ["sed", "-e", sed_expression],
                input=original,
                capture_output=True,
                text=True,
                check=True,
            )
            return result.stdout

        actual = transformed(expression)
        self.assertIn("        mavenLocal {\n            content {", actual)
        self.assertIn('includeGroupByRegex("org\\\\.linphone.*")', actual)
        self.assertNotIn("download.linphone.org/maven_repository/", actual)

        malformed = transformed(expression.replace("mavenLocal {", "mavenLocal()"))
        self.assertNotEqual(malformed, actual)
        self.assertNotIn("        mavenLocal {\n            content {", malformed)

    def test_tag_filter_accepts_stable_and_rejects_alpha(self):
        recipe = (REAL / "fdroid/org.evensteven.phone.yml").read_text()
        mode = re.search(r"(?m)^UpdateCheckMode:\s+Tags\s+(.+)$", recipe)
        self.assertIsNotNone(mode)
        pattern = mode.group(1)
        self.assertIsNotNone(re.fullmatch(pattern, "v1.2.0"))
        self.assertIsNotNone(re.fullmatch(pattern, "v1.2.0-alpha.1"))
        self.assertIsNone(re.fullmatch(pattern, "v1.2.0-alpha.2"))
        self.assertIsNone(re.fullmatch(pattern, "v1.2.0-beta.1"))

    def test_linphone_build_logs_only_failure_tail_and_preserves_status(self):
        recipe = (REAL / "fdroid/org.evensteven.phone.yml").read_text()
        lines = recipe.splitlines()
        build_line = next(
            index
            for index, line in enumerate(lines)
            if line.startswith("      - cmake --build build-android --parallel 6 ")
        )
        command = lines[build_line].strip()[2:] + " " + lines[build_line + 1].strip()
        with tempfile.TemporaryDirectory() as tmp:
            build_dir = Path(tmp) / "build-android"
            build_dir.mkdir()
            success = command.replace(
                "cmake --build build-android --parallel 6", "printf 'success\\n'"
            )
            ok = subprocess.run(
                ["bash", "-c", success], cwd=build_dir.parent, capture_output=True, text=True
            )
            self.assertEqual(ok.returncode, 0, ok.stderr)
            self.assertEqual(ok.stdout, "")
            self.assertEqual((build_dir / "compile.log").read_text(), "success\n")

            failing = command.replace(
                "cmake --build build-android --parallel 6",
                "python3 -c 'import sys; [print(f\"line {i}\") for i in range(1, 121)]; sys.exit(23)'",
            )
            failed = subprocess.run(
                ["bash", "-c", failing], cwd=build_dir.parent, capture_output=True, text=True
            )
            self.assertEqual(failed.returncode, 23, failed.stderr)
            self.assertEqual(len(failed.stdout.splitlines()), 100)
            self.assertNotIn("line 20", failed.stdout)
            self.assertIn("line 21", failed.stdout)
            self.assertIn("line 120", failed.stdout)

    def test_linphone_log_validator_accepts_matching_shell_status_name(self):
        recipe_path = self.root / "fdroid/org.evensteven.phone.yml"
        recipe = recipe_path.read_text()
        self.assertIn('rc=$?; tail -n 100 build-android/compile.log; exit "$rc";', recipe)
        recipe_path.write_text(
            recipe.replace(
                'rc=$?; tail -n 100 build-android/compile.log; exit "$rc";',
                'build_status=$?; tail -n 100 build-android/compile.log; exit "$build_status";',
            )
        )
        result = validate(self.root)
        check = next(
            c for c in result["checks"]
            if c["check"] == "linphone_build_logs_bounded_on_failure"
        )
        self.assertTrue(check["ok"], check)

    def test_fdroid_ndk_path_removal_is_guarded(self):
        recipe = (REAL / "fdroid/org.evensteven.phone.yml").read_text()
        commands = [
            line.strip()[2:]
            for line in recipe.splitlines()
            if line.startswith("      - ") and "ndkPath = ndkHome" in line
        ]
        self.assertEqual(len(commands), 3)
        source = (REAL / "app/build.gradle.kts").read_text()
        self.assertEqual(source.count("            ndkPath = ndkHome"), 1)

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            gradle = root / "build.gradle.kts"
            gradle.write_text(source)
            result = subprocess.run(
                ["bash", "-e", "-c", "; ".join(commands)], cwd=root, capture_output=True, text=True
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            edited = gradle.read_text()
            self.assertNotIn("            ndkPath = ndkHome", edited)
            self.assertIn("if (!revision.isNullOrBlank()) ndkVersion = revision", edited)

            gradle.write_text(source.replace("            ndkPath = ndkHome", "            ndkPath = otherHome"))
            drift = subprocess.run(
                ["bash", "-e", "-c", commands[0]], cwd=root, capture_output=True, text=True
            )
            self.assertNotEqual(drift.returncode, 0)
            self.assertIn("ndkPath = otherHome", gradle.read_text())


class ReleaseChecks(Case):
    def setUp(self):
        super().setUp()
        for args in (("init", "-q"), ("config", "user.name", "Fixture"),
                     ("config", "user.email", "fixture@example.invalid"),
                     ("add", "."), ("commit", "-qm", "baseline")):
            subprocess.run(["git", "-C", str(self.root), *args], check=True, capture_output=True)

    def candidate(self, bump, changelog=False):
        name, code = validate(self.root)["gradle_version"]
        code = int(code)
        new = code + bump
        recipe = "fdroid/org.evensteven.phone.yml"
        self.mutate("app/build.gradle.kts", f'versionName = "{name}"', 'versionName = "9.9.9"')
        self.mutate(recipe, f"versionName: {name}", "versionName: 9.9.9")
        self.mutate(recipe, f"CurrentVersion: {name}", "CurrentVersion: 9.9.9")
        if bump:
            self.mutate("app/build.gradle.kts", f"versionCode = {code}", f"versionCode = {new}")
            self.mutate(recipe, f"versionCode: {code}", f"versionCode: {new}")
            self.mutate(recipe, f"CurrentVersionCode: {code}", f"CurrentVersionCode: {new}")
        if changelog:
            notes = self.root / f"fastlane/metadata/android/en-US/changelogs/{new}.txt"
            notes.parent.mkdir(parents=True, exist_ok=True)
            notes.write_text("Release notes\n")
        return validate(self.root, release_check=True, base_ref="HEAD")

    def test_release_requires_bump_and_changelog_before_tag(self):
        result = self.candidate(0)
        failed = {c["check"] for c in result["checks"] if not c["ok"]}
        self.assertIn("release_version_code_bumped", failed)
        self.assertIn("release_changelog_present", failed)

    def test_release_passes_with_bump_and_changelog(self):
        result = self.candidate(1, changelog=True)
        self.assertEqual(result["verdict"], "READY", [c for c in result["checks"] if not c["ok"]])

    def test_last_final_tag_is_a_floor(self):
        subprocess.run(["git", "-C", str(self.root), "tag", "v1.1.9"], check=True)
        result = self.candidate(0, changelog=True)
        self.assertFalse(next(c["ok"] for c in result["checks"]
                              if c["check"] == "release_version_code_bumped"))


class MutationTests(Case):
    def test_linphone_catalog_drift_fails(self):
        self.mutate("gradle/libs.versions.toml", 'linphone = "5.5.52"', 'linphone = "5.5.53"')
        self.fails("linphone_build_pin_matches_catalog")

    def test_linphone_aar_path_drift_fails(self):
        self.mutate("fdroid/org.evensteven.phone.yml", "/linphone-sdk-android/5.5.52", "/linphone-sdk-android/5.5.53")
        self.fails("linphone_build_pin_matches_catalog")

    def test_go_module_drift_fails(self):
        self.mutate("tailscale-bridge/go.mod", "go 1.27.4", "go 1.27.5")
        self.fails("go_build_pin_matches_module")

    def test_ndk_pin_drift_fails(self):
        self.mutate("fdroid/org.evensteven.phone.yml", "ndk: 27.2.12479018", "ndk: 27.3.0")
        self.fails("ndk_build_pin_matches_source_selection")

    def test_ci_must_run_fdroid_validator(self):
        self.mutate(".github/workflows/android-ci.yml", "python3 scripts/fdroid_checks.py . --release-check", "true")
        self.fails("ci_fdroid_checks_enforced")

    def test_linphone_log_validator_rejects_mismatched_status_variable(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            'rc=$?; tail -n 100 build-android/compile.log; exit "$rc";',
            'status=$?; tail -n 100 build-android/compile.log; exit "$rc";',
        )
        self.fails("linphone_build_logs_bounded_on_failure")

    def test_updatecheck_tags_without_stable_filter_fails(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            r"UpdateCheckMode: Tags ^(v[0-9]+\.[0-9]+\.[0-9]+|v1\.2\.0-alpha\.1)$",
            "UpdateCheckMode: Tags",
        )
        self.fails("autoupdate_version_tags")

    def test_gradle_version_bump_breaks_recipe_match(self):
        self.mutate(
            "app/build.gradle.kts",
            f'versionName = "{validate(REAL)["gradle_version"][0]}"',
            'versionName = "9.9.9"',
        )
        self.fails("recipe_version_matches_gradle")

    def test_current_version_code_forge(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            f"CurrentVersionCode: {validate(REAL)['gradle_version'][1]}",
            "CurrentVersionCode: 99",
        )
        self.fails("current_version_matches_gradle")

    def test_npu_captions_in_fdroid_build_fails(self):
        # #834: Qualcomm runtime files never ship in the F-Droid build.
        self.mutate(
            "app/build.gradle.kts",
            "val npuCaptions = !engineFree && !fdroidWithoutAmr",
            "val npuCaptions = !engineFree",
        )
        self.fails("fdroid_builds_have_no_npu_captions")

    def test_amr_removal_missing(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            "rm -f src/main/jniLibs/*/libmsamr.so",
            "true",
        )
        self.fails("amr_removed_in_prebuild")

    def test_amr_removal_after_property_order(self):
        p = self.root / "fdroid/org.evensteven.phone.yml"
        t = p.read_text()
        t = t.replace("- rm -f src/main/jniLibs/*/libmsamr.so\n", "").replace(
            "echo fdroidWithoutAmr=true >> ../gradle.properties",
            "echo fdroidWithoutAmr=true >> ../gradle.properties\n      - rm -f src/main/jniLibs/*/libmsamr.so",
        )
        p.write_text(t)
        self.fails("amr_removal_before_property")

    def test_prebuilt_g729_left_in_recipe(self):
        self.mutate("fdroid/org.evensteven.phone.yml", "rm -f src/main/jniLibs/*/libmsbcg729.so", "true")
        self.fails("g729_built_from_source")

    def test_g729_not_built_into_sdk(self):
        self.mutate("fdroid/org.evensteven.phone.yml", "-DENABLE_G729=ON", "-DENABLE_G729=OFF")
        self.fails("g729_built_from_source")

    def test_g729_payload_guard_not_applied(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            'patch --batch --forward --no-backup-if-mismatch -p1 < "$g729_guard"',
            "true",
        )
        self.fails("g729_payload_guard_applied")

    def test_version_suffix_not_disabled(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            "echo versionSuffix=off >> ../gradle.properties",
            "echo versionSuffix=on >> ../gradle.properties",
        )
        self.fails("fdroid_version_suffix_off")

    def test_property_name_typo_in_gradle(self):
        self.mutate(
            "app/build.gradle.kts",
            'gradleProperty("fdroidWithoutAmr")',
            'gradleProperty("fdroidWithoutAMR")',
        )
        self.fails("gradle_reads_fdroid_property")

    def test_property_set_false(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            "fdroidWithoutAmr=true",
            "fdroidWithoutAmr=false",
        )
        self.fails("fdroid_property_set_in_prebuild")

    def test_ci_release_gate_loses_amr_requirement(self):
        # Remove BOTH requirement forms everywhere: the checker counts
        # "--require-lib libmsamr.so" plus the ABI-qualified
        # "--require-lib arm64-v8a/libmsamr.so" (PR #309), so removing
        # only the exact form can leave the count >= 2 in a merged tree.
        self.mutate(".github/workflows/android-ci.yml", "--require-lib libmsamr.so", "", count=100)
        ci = self.root / ".github/workflows/android-ci.yml"
        if "--require-lib arm64-v8a/libmsamr.so" in ci.read_text():
            self.mutate(
                ".github/workflows/android-ci.yml",
                "--require-lib arm64-v8a/libmsamr.so",
                "",
                count=100,
            )
        self.fails("ci_release_gate_requires_amr")

    def test_ci_release_gate_loses_linphone_requirement(self):
        # Remove BOTH requirement forms everywhere: the checker counts the
        # bare "--require-lib liblinphone.so" (>= 4 engine-full sites) plus
        # the ABI-qualified "--require-lib arm64-v8a/liblinphone.so"
        # (>= 3), so removing only the exact form can leave the count in a
        # merged tree.
        self.mutate(".github/workflows/android-ci.yml", "--require-lib liblinphone.so", "", count=100)
        ci = self.root / ".github/workflows/android-ci.yml"
        if "--require-lib arm64-v8a/liblinphone.so" in ci.read_text():
            self.mutate(
                ".github/workflows/android-ci.yml",
                "--require-lib arm64-v8a/liblinphone.so",
                "",
                count=100,
            )
        self.fails("ci_release_gate_requires_linphone")

    def test_ci_enginefree_gains_linphone_requirement(self):
        # Inject the bare requirement into the engine-free job's arm64 APK
        # verify: engine-free drops Linphone by design, so requiring it
        # there would fail a correct build.
        old = (
            "--require-lib libgojni.so --require-lib libmsamr.so \\\n"
            "            --require-zipalign app/build/outputs/apk/release/"
            "app-arm64-v8a-release-unsigned.apk"
        )
        new = (
            "--require-lib libgojni.so --require-lib libmsamr.so "
            "--require-lib liblinphone.so \\\n"
            "            --require-zipalign app/build/outputs/apk/release/"
            "app-arm64-v8a-release-unsigned.apk"
        )
        self.mutate(".github/workflows/android-ci.yml", old, new)
        self.fails("ci_enginefree_requires_no_linphone")

    def test_ci_enginefree_gains_linphone_abi_requirement(self):
        # Inject the ABI-qualified requirement into the engine-free job's
        # bundle-split verify (same reason: engine-free drops Linphone).
        old = (
            "--require-lib arm64-v8a/libmsamr.so --require-lib arm64-v8a/libgojni.so "
            "--require-lib arm64-v8a/libsqlcipher.so \\\n"
            '            "$RUNNER_TEMP/ef-arm64.apks"'
        )
        new = (
            "--require-lib arm64-v8a/libmsamr.so --require-lib arm64-v8a/libgojni.so "
            "--require-lib arm64-v8a/libsqlcipher.so "
            "--require-lib arm64-v8a/liblinphone.so \\\n"
            '            "$RUNNER_TEMP/ef-arm64.apks"'
        )
        self.mutate(".github/workflows/android-ci.yml", old, new)
        self.fails("ci_enginefree_requires_no_linphone")

    def test_ci_fdroid_step_property_dropped(self):
        self.mutate(".github/workflows/android-ci.yml", "-PfdroidWithoutAmr=true", "")
        self.fails("ci_fdroid_step_sets_property")

    def test_updatecheckdata_regex_broken(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            r"versionCode\s*=\s*(\d+)",
            "versionCd\\s*=\\s*(\\d+)",
        )
        self.fails("updatecheckdata_extracts_versions")

    def test_repo_owner_forge(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            "Repo: https://github.com/Token-Furnace/EvenSteven.git",
            "Repo: https://github.com/EvilCorp/EvenSteven.git",
        )
        self.fails("repo_is_git_token_furnace")

    def test_license_forge(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml", "License: GPL-3.0-only", "License: MIT"
        )
        self.fails("license_gpl3_only")

    def test_download_tool_introduced(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            "apt-get update",
            "apt-get update && curl -O https://example.org/x.so",
        )
        self.fails("no_download_tools")

    def test_gomobile_pin_drift_in_recipe(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            "gomobile@v0.0.0-20261202152028-1141fba19917",
            "gomobile@v0.0.0-20990101000000000000",
        )
        self.fails("gomobile_pin_consistent")

    def test_gobind_pin_drift_in_recipe(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            "gobind@v0.0.0-20261202152028-1141fba19917",
            "gobind@v0.0.0-20990101000000000000",
        )
        self.fails("gomobile_pin_consistent")

    def test_recipe_firebase_rm_missing(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            "rm -r liblinphone/wrappers/java/classes/org/linphone/core/tools/firebase",
            "true",
        )
        self.fails("recipe_firebase_stripped")

    def test_settings_maven_url_broken(self):
        self.mutate(
            "settings.gradle.kts",
            "https://download.linphone.org/maven_repository/",
            "https://download.example.org/maven_repository/",
        )
        self.fails("recipe_maven_redirect")

    def test_recipe_tailscale_build_missing(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            "bash ../scripts/build-tailscale-bridge.sh",
            "true",
        )
        self.fails("recipe_builds_tailscale")

    def test_recipe_tailscale_aarless_mode_passes(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            "bash ../scripts/build-tailscale-bridge.sh",
            "echo withoutEmbeddedTailscale=true >> ../gradle.properties",
        )
        r = validate(self.root, tailscale="aarless")
        self.assertEqual(r["tailscale_mode"], "aarless", r)
        for name in ("recipe_tailscale_mode_consistent",
                     "recipe_tailscale_mode_matches",
                     "recipe_builds_tailscale", "srclibs_pinned"):
            self.assertTrue(
                any(c["check"] == name and c["ok"] for c in r["checks"]),
                (name, r["checks"]),
            )
        # Auto-detect agrees.
        self.assertEqual(validate(self.root)["tailscale_mode"], "aarless")

    def test_recipe_tailscale_both_present_fails_consistency(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            "bash ../scripts/build-tailscale-bridge.sh",
            "bash ../scripts/build-tailscale-bridge.sh && "
            "echo withoutEmbeddedTailscale=true >> ../gradle.properties",
        )
        self.fails("recipe_tailscale_mode_consistent")

    def test_recipe_tailscale_explicit_mismatch_fails(self):
        # Real (bundled) recipe validated as aarless must fail the match.
        r = validate(self.root, tailscale="aarless")
        self.assertTrue(
            any(c["check"] == "recipe_tailscale_mode_matches" and not c["ok"]
                for c in r["checks"]),
            r["checks"],
        )

    def test_gradle_gms_exclude_missing(self):
        self.mutate(
            "engine-linphone/build.gradle.kts",
            'exclude(group = "com.google.android.gms")',
            "",
        )
        self.fails("gradle_excludes_firebase_gms")

    def test_gradle_exclude_nested_comment_fail(self):
        # ccpump #813 bc2191e3: Kotlin block comments nest.
        self.mutate(
            "engine-linphone/build.gradle.kts",
            'exclude(group = "com.google.firebase")',
            '/* outer /* inner */ exclude(group = "com.google.firebase") */',
        )
        self.fails("gradle_excludes_firebase_gms")

    def test_gradle_exclude_in_raw_string_fail(self):
        self.mutate(
            "engine-linphone/build.gradle.kts",
            'exclude(group = "com.google.firebase")',
            'val note = """exclude(group = "com.google.firebase")"""',
        )
        self.fails("gradle_excludes_firebase_gms")

    def test_missing_bridge_script_fails(self):
        (self.root / "scripts/build-tailscale-bridge.sh").unlink()
        self.fails("exists:scripts/build-tailscale-bridge.sh")

    def test_char_literal_escape_does_not_desync_spans(self):
        # ccpump #813 c2-r2 defect 4: escaped char literals must not
        # desynchronise span tracking for later needles.
        from fdroid_checks import _comment_string_spans, _needle_outside_spans

        text = (
            "val a = '\\''\n"
            "val b = \"\\\\\"\n"
            'exclude(group = "com.google.firebase")\n'
            "/* outer /* inner */ exclude(group = \"com.google.android.gms\") */\n"
        )
        spans = _comment_string_spans(text)
        self.assertTrue(
            _needle_outside_spans(text, 'exclude(group = "com.google.firebase")', spans)
        )
        self.assertFalse(
            _needle_outside_spans(text, 'exclude(group = "com.google.android.gms")', spans)
        )

    def test_gradle_excludes_commented_out_fail(self):
        # ccpump #813 c2: commented-out excludes must not satisfy the check.
        self.mutate(
            "engine-linphone/build.gradle.kts",
            'exclude(group = "com.google.firebase")',
            '// exclude(group = "com.google.firebase")',
        )
        self.fails("gradle_excludes_firebase_gms")

    def test_manifest_firebase_remover_missing(self):
        self.mutate(
            "app/src/main/AndroidManifest.xml",
            'tools:node="remove"',
            "",
        )
        self.fails("gradle_excludes_firebase_gms")

    def test_missing_file_fails_closed(self):
        (self.root / "LICENSE").unlink()
        r = validate(self.root)
        self.assertEqual(r["verdict"], "FAIL")

    def test_disable_removed_still_ready_no_warning(self):
        self.mutate(
            "fdroid/org.evensteven.phone.yml",
            "    disable: Awaiting clean F-Droid buildserver rehearsal\n",
            "",
        )
        r = validate(self.root)
        self.assertEqual(r["verdict"], "READY")
        self.assertEqual(r["warnings"], [])


if __name__ == "__main__":
    unittest.main(verbosity=2)
