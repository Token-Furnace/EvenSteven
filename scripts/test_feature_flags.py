"""Runtime capability flag wiring for issue #24 F2.

Pins that app/build.gradle.kts publishes the existing Gradle vals as
BuildConfig booleans (sourced from the vals, never hardcoded literals),
that the pure feature-api provider stays Android-free, and that
LinphoneEngine surfaces the AMR-omitted state. Style follows
test_play_policy.py; mutation cases run on in-memory copies of the
real gradle/provider text and must genuinely fail `problems`.
"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
APP_GRADLE = ROOT / "app/build.gradle.kts"
PROVIDER = (
    ROOT
    / "feature-api/src/main/kotlin/org/evensteven/feature/BundledFeatures.kt"
)
ENGINE = (
    ROOT
    / "engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"
)

# (BuildConfig field, Gradle val, Gradle property it is read from)
FLAGS = (
    ("FDROID_WITHOUT_AMR", "fdroidWithoutAmr", "fdroidWithoutAmr"),
    ("SMS_ROLE_PROOF", "smsRoleProof", "smsRoleProof"),
    ("WITHOUT_EMBEDDED_TAILSCALE", "withoutEmbeddedTailscale", "withoutEmbeddedTailscale"),
    ("MLKIT_ENGINE", "mlkitEngine", "mlkitEngine"),
)


def problems(gradle: str, provider: str):
    """Return wiring problems for the given gradle/provider texts."""
    out = []
    version_pos = gradle.find("versionName =")
    for field, val, prop in FLAGS:
        if not re.search(
            rf'val\s+{val}\s*=\s*providers\.gradleProperty\("{prop}"\)', gradle
        ):
            out.append(f"missing Gradle val {val} from property {prop}")
        # Greedy (.+) up to the last ')' on the line: the sourcing
        # expression itself ends in .toString(), so a non-greedy
        # capture would stop at the inner paren.
        m = re.search(
            rf'(?m)^[^\n]*buildConfigField\("boolean",\s*"{field}",\s*(.+)\)\s*$',
            gradle,
        )
        if m is None:
            out.append(f"missing BuildConfig field {field}")
            continue
        expr = m.group(1).strip()
        if expr != f"{val}.toString()":
            out.append(f"BuildConfig {field} not sourced from {val}: {expr!r}")
        if version_pos >= 0 and m.start() < version_pos:
            out.append(f"BuildConfig {field} not in defaultConfig (after versionName)")
    if re.search(r"(?m)^import\s+(?:android\.|androidx\.|java\.sql\.)", provider):
        out.append("provider imports Android/AndroidX/java.sql")
    if "enum class OptionalFeature" not in provider or "AMR_CODEC" not in provider:
        out.append("provider missing OptionalFeature.AMR_CODEC")
    if "object BundledFeatures" not in provider:
        out.append("provider missing object BundledFeatures")
    return out


class FeatureFlags(unittest.TestCase):
    def setUp(self):
        self.gradle = APP_GRADLE.read_text()
        self.provider = PROVIDER.read_text()

    def test_real_tree_wiring_ok(self):
        self.assertEqual(problems(self.gradle, self.provider), [])

    def test_engine_surfaces_amr_omission(self):
        engine = ENGINE.read_text()
        # #22 seam pin (ccpump #813 c3): the engine must feed its injected
        # fdroidWithoutAmr field into BundledFeatures; the old
        # BuildConfig.FDROID_WITHOUT_AMR literal only matched a log string.
        self.assertIn("fdroidWithoutAmr = fdroidWithoutAmr,", engine)
        self.assertIn("smsRoleProof = smsRoleProof", engine)
        self.assertIn("BundledFeatures.bundledFeatures", engine)
        self.assertIn("AMR omitted (fdroidWithoutAmr)", engine)

    def test_hardcoded_false_amr_field_fails(self):
        mutated = self.gradle.replace("fdroidWithoutAmr.toString()", "false")
        self.assertNotEqual(mutated, self.gradle)
        found = problems(mutated, self.provider)
        self.assertTrue(found, "hardcoded false must fail the guard")
        self.assertTrue(any("FDROID_WITHOUT_AMR" in p for p in found), found)

    def test_hardcoded_false_tailscale_field_fails(self):
        mutated = self.gradle.replace("withoutEmbeddedTailscale.toString()", "false")
        self.assertNotEqual(mutated, self.gradle)
        found = problems(mutated, self.provider)
        self.assertTrue(found, "hardcoded false must fail the guard")
        self.assertTrue(any("WITHOUT_EMBEDDED_TAILSCALE" in p for p in found), found)

    def test_hardcoded_false_sms_field_fails(self):
        mutated = self.gradle.replace("smsRoleProof.toString()", "false")
        self.assertNotEqual(mutated, self.gradle)
        found = problems(mutated, self.provider)
        self.assertTrue(found, "hardcoded false must fail the guard")
        self.assertTrue(any("SMS_ROLE_PROOF" in p for p in found), found)

    def test_missing_amr_field_fails(self):
        mutated = re.sub(
            r'(?m)^[^\n]*buildConfigField\("boolean",\s*"FDROID_WITHOUT_AMR"[^\n]*\n',
            "",
            self.gradle,
        )
        self.assertNotEqual(mutated, self.gradle)
        found = problems(mutated, self.provider)
        self.assertTrue(any("FDROID_WITHOUT_AMR" in p for p in found), found)

    def test_property_rename_fails(self):
        mutated = self.gradle.replace(
            'gradleProperty("fdroidWithoutAmr")', 'gradleProperty("fdroidWithoutAMR")'
        )
        self.assertNotEqual(mutated, self.gradle)
        found = problems(mutated, self.provider)
        self.assertTrue(any("fdroidWithoutAmr" in p for p in found), found)

    def test_android_import_in_provider_fails(self):
        mutated = self.provider + "\nimport android.os.Build\n"
        found = problems(self.gradle, mutated)
        self.assertTrue(found, "Android import in provider must fail the guard")
        self.assertTrue(any("Android" in p for p in found), found)


SETTINGS = ROOT / "settings.gradle.kts"

# Issue #708: the googlePush switch must use VALUE semantics in both
# settings (module inclusion) and app (dependency + BuildConfig), never
# presence: bare/empty and =true are ON (documented bare opt-in kept),
# absent and =false are OFF, anything else is rejected at configuration,
# and fdroidWithoutAmr=true + Google-ON is rejected in settings before
# any project configures.
GOOGLE_VALUE_FRAGMENTS = (
    'equals("true", ignoreCase = true)',
    'equals("false", ignoreCase = true)',
    "isEmpty() -> true",
    "Invalid -PgooglePush value",
)


def google_problems(settings: str, app: str):
    """Return #708 googlePush switch problems for the given texts."""
    out = []
    for name, text in (("settings", settings), ("app", app)):
        if 'gradleProperty("googlePush").isPresent' in text:
            out.append(f"{name}: presence-based googlePush (.isPresent) trap (#708)")
        for frag in GOOGLE_VALUE_FRAGMENTS:
            if frag not in text:
                out.append(f"{name}: missing googlePush value fragment {frag!r}")
        if "else -> throw" not in text:
            out.append(f"{name}: missing rejecting else branch (#708)")
        # Exact canonical shape inside the googlePush when block only:
        # four canonical condition/result pairs + throwing else. Any
        # extra branch (always-true, permissive catch-all, truthy
        # non-literal result) is a problem - ccpump r2/r1 on #727.
        start = text.find("val googlePush = when {")
        if start >= 0:
            i = text.find("{", start)
            depth, j = 0, i
            while j < len(text):
                if text[j] == "{":
                    depth += 1
                elif text[j] == "}":
                    depth -= 1
                    if depth == 0:
                        break
                j += 1
            kinds = []
            for line in text[i:j].splitlines():
                s = line.strip()
                if not s or s.startswith("//") or "->" not in s:
                    continue
                cond, result = s.split("->", 1)
                result = result.strip()
                c = cond.strip()
                if c == "else":
                    kind, ok = "else", result.startswith("throw")
                elif re.fullmatch(r"googlePushRaw\s*==\s*null", c):
                    kind, ok = "null", result == "false"
                elif re.fullmatch(r"googlePushRaw\.isEmpty\(\)", c):
                    kind, ok = "empty", result == "true"
                elif re.fullmatch(
                        r'googlePushRaw\.equals\("true",\s*ignoreCase\s*=\s*true\)', c):
                    kind, ok = "true", result == "true"
                elif re.fullmatch(
                        r'googlePushRaw\.equals\("false",\s*ignoreCase\s*=\s*true\)', c):
                    kind, ok = "false", result == "false"
                else:
                    kind, ok = None, False
                if not ok:
                    out.append(f"{name}: non-canonical when branch: {s!r}")
                else:
                    kinds.append(kind)
            if sorted(kinds) != ["else", "empty", "false", "null", "true"]:
                out.append(
                    f"{name}: when shape is not exactly the canonical "
                    f"five branches: {sorted(kinds)}")
    if "if (googlePush)" not in settings or 'include(":feature-push-google")' not in settings:
        out.append("settings: :feature-push-google not gated on parsed googlePush")
    if "incompatible with -PfdroidWithoutAmr=true" not in settings:
        out.append("settings: missing F-Droid/Google incompatibility guard (#708)")
    cm = re.search(
        r'if\s*\(\s*googlePush\s*&&\s*providers\.gradleProperty\("fdroidWithoutAmr"\)\.orNull\s*==\s*"true"\s*\)',
        settings)
    if not cm:
        out.append("settings: F-Droid combo guard condition not pinned (#708)")
    else:
        i = settings.find("{", cm.end())
        if i < 0:
            out.append(
                "settings: F-Droid combo guard condition not followed by a "
                "block (#708)")
        else:
            depth, j = 0, i
            while j < len(settings):
                if settings[j] == "{":
                    depth += 1
                elif settings[j] == "}":
                    depth -= 1
                    if depth == 0:
                        break
                j += 1
            body = settings[i:j]
            if not re.search(r"throw\s+org\.gradle\.api\.GradleException\s*\(", body):
                out.append(
                    "settings: F-Droid combo guard condition present but does "
                    "not throw GradleException (#708)")
    m = re.search(
        rf'(?m)^[^\n]*buildConfigField\("boolean",\s*"GOOGLE_PUSH",\s*(.+)\)\s*$',
        app,
    )
    if m is None:
        out.append("missing BuildConfig field GOOGLE_PUSH")
    elif m.group(1).strip() != "googlePush.toString()":
        out.append(f"BuildConfig GOOGLE_PUSH not sourced from googlePush: {m.group(1)!r}")
    if "if (googlePush)" not in app or 'project(":feature-push-google")' not in app:
        out.append("app: :feature-push-google dependency not gated on parsed googlePush")
    return out


class GooglePushSwitch(unittest.TestCase):
    def setUp(self):
        self.settings = SETTINGS.read_text()
        self.gradle = APP_GRADLE.read_text()

    def test_real_tree_value_semantics_ok(self):
        self.assertEqual(google_problems(self.settings, self.gradle), [])

    def test_presence_trap_in_app_fails(self):
        mutated = self.gradle.replace(
            'providers.gradleProperty("googlePush").orNull',
            'providers.gradleProperty("googlePush").isPresent',
        )
        self.assertNotEqual(mutated, self.gradle)
        found = google_problems(self.settings, mutated)
        self.assertTrue(any("presence" in p for p in found), found)

    def test_presence_trap_in_settings_fails(self):
        mutated = self.settings.replace("if (googlePush) {", "if (providers.gradleProperty(\"googlePush\").isPresent) {")
        self.assertNotEqual(mutated, self.settings)
        found = google_problems(mutated, self.gradle)
        self.assertTrue(any("presence" in p for p in found), found)

    def test_missing_invalid_rejection_fails(self):
        mutated = self.settings.replace(
            "Invalid -PgooglePush value", "Invalid googlePush value"
        )
        self.assertNotEqual(mutated, self.settings)
        found = google_problems(mutated, self.gradle)
        self.assertTrue(any("Invalid -PgooglePush" in p for p in found), found)

    def test_missing_fdroid_guard_fails(self):
        mutated = self.settings.replace(
            "incompatible with -PfdroidWithoutAmr=true", "incompatible inputs"
        )
        self.assertNotEqual(mutated, self.settings)
        found = google_problems(mutated, self.gradle)
        self.assertTrue(any("F-Droid" in p for p in found), found)

    def test_bare_empty_off_fails(self):
        # ccpump r2: flipping bare/empty to OFF must fail the pin (the
        # documented bare opt-in stays ON).
        mutated_s = self.settings.replace(
            "isEmpty() -> true", "isEmpty() -> false")
        mutated_a = self.gradle.replace(
            "isEmpty() -> true", "isEmpty() -> false")
        self.assertNotEqual(mutated_s, self.settings)
        self.assertNotEqual(mutated_a, self.gradle)
        found = google_problems(mutated_s, mutated_a)
        self.assertTrue(found, "bare-empty flipped OFF must fail the pin")

    def test_prepended_always_true_branch_fails(self):
        def mut(t):
            return t.replace(
                "googlePushRaw == null -> false",
                "true -> true\n    googlePushRaw == null -> false", 1)
        ms, ma = mut(self.settings), mut(self.gradle)
        self.assertNotEqual(ms, self.settings)
        self.assertNotEqual(ma, self.gradle)
        self.assertTrue(google_problems(ms, ma),
                        "prepended always-true branch must fail the pin")

    def test_else_accepting_fails(self):
        def mut(t):
            return t.replace(
                "else -> throw org.gradle.api.GradleException(",
                "else -> true // throw org.gradle.api.GradleException(", 1)
        ms, ma = mut(self.settings), mut(self.gradle)
        self.assertNotEqual(ms, self.settings)
        self.assertNotEqual(ma, self.gradle)
        self.assertTrue(google_problems(ms, ma),
                        "accepting else must fail the pin")

    def test_truthy_nonliteral_extra_branch_fails(self):
        def mut(t):
            return t.replace(
                "    else -> throw",
                "    googlePushRaw.isNotBlank() -> !false\n"
                "    else -> throw", 1)
        ms, ma = mut(self.settings), mut(self.gradle)
        self.assertNotEqual(ms, self.settings)
        self.assertNotEqual(ma, self.gradle)
        self.assertTrue(google_problems(ms, ma),
                        "truthy non-literal extra branch must fail")

    def test_negated_empty_branch_fails(self):
        def mut(t):
            return t.replace("googlePushRaw.isEmpty() -> true",
                             "!googlePushRaw.isEmpty() -> true", 1)
        ms, ma = mut(self.settings), mut(self.gradle)
        self.assertNotEqual(ms, self.settings)
        self.assertNotEqual(ma, self.gradle)
        self.assertTrue(google_problems(ms, ma),
                        "negated isEmpty branch must fail the pin")

    def test_inverted_fdroid_guard_fails(self):
        mutated = self.settings.replace(
            'providers.gradleProperty("fdroidWithoutAmr").orNull == "true"',
            'providers.gradleProperty("fdroidWithoutAmr").orNull != "true"', 1)
        self.assertNotEqual(mutated, self.settings)
        found = google_problems(mutated, self.gradle)
        self.assertTrue(
            any("F-Droid combo guard condition" in p for p in found), found)

    def test_compound_result_branch_fails(self):
        def mut(t):
            return t.replace("googlePushRaw == null -> false",
                             "googlePushRaw == null -> false || true", 1)
        ms, ma = mut(self.settings), mut(self.gradle)
        self.assertNotEqual(ms, self.settings)
        self.assertNotEqual(ma, self.gradle)
        self.assertTrue(google_problems(ms, ma),
                        "compound result branch must fail the pin")

    def test_weakened_fdroid_guard_fails(self):
        mutated = self.settings.replace(
            "if (googlePush &&", "if (false &&", 1)
        self.assertNotEqual(mutated, self.settings)
        found = google_problems(mutated, self.gradle)
        self.assertTrue(
            any("F-Droid combo guard condition" in p for p in found), found)

    def test_hardcoded_google_push_field_fails(self):
        mutated = re.sub(
            r'(buildConfigField\("boolean",\s*"GOOGLE_PUSH",\s*)googlePush\.toString\(\)',
            r"\1false",
            self.gradle,
        )
        self.assertNotEqual(mutated, self.gradle)
        found = google_problems(self.settings, mutated)
        self.assertTrue(any("GOOGLE_PUSH" in p for p in found), found)

    def test_combo_throw_replaced_by_println_fails(self):
        # seat 2/2 D4: condition + message kept, rejection neutered
        # (throw -> println) must fail the pin.
        old = ('if (googlePush && providers.gradleProperty("fdroidWithoutAmr")'
               '.orNull == "true") {\n'
               '    throw org.gradle.api.GradleException(\n'
               '        "-PgooglePush (bare/true) is incompatible with '
               '-PfdroidWithoutAmr=true: " +\n'
               '            "F-Droid builds must not bundle Firebase/GMS '
               '(issue #708)"\n'
               '    )\n'
               '}\n')
        new = ('if (googlePush && providers.gradleProperty("fdroidWithoutAmr")'
               '.orNull == "true") {\n'
               '    println("-PgooglePush (bare/true) is incompatible with '
               '-PfdroidWithoutAmr=true: " +\n'
               '            "F-Droid builds must not bundle Firebase/GMS '
               '(issue #708)")\n'
               '}\n')
        mutated = self.settings.replace(old, new)
        self.assertNotEqual(mutated, self.settings)
        found = google_problems(mutated, self.gradle)
        self.assertTrue(
            any("does not throw GradleException" in p for p in found), found)


if __name__ == "__main__":
    unittest.main(verbosity=2)
