"""Tests for check_foreground_service_types.py (hermetic temp trees)."""

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
CHK = HERE / "check_foreground_service_types.py"
REPO_ROOT = HERE.parent

MANIFEST_REL = "app/src/main/AndroidManifest.xml"
KT_REL = "app/src/main/java/org/evensteven/phone/service/FixtureService.kt"
REAL_KT_REL = (
    "app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt"
)

PHONE = "ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL"
DATA = "ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC"
CAMERA = "ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA"

MANIFEST = """\
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application>
        <service
            android:name=".service.{service}"
            android:exported="false"{type_attr} />
    </application>
</manifest>
"""

SERVICE = """\
package org.evensteven.phone.service

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat

class {name} : Service() {{
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {{
{body}
        return START_STICKY
    }}
}}
"""

DECLARED_SUBSET = f"""
        ServiceCompat.startForeground(
            this, 1, notif,
            {PHONE} or {DATA}
        )
"""

UNDECLARED = f"""
        ServiceCompat.startForeground(this, 1, notif, {PHONE} or {CAMERA})
"""

ZERO_TYPE = """
        ServiceCompat.startForeground(this, 1, notif, 0)
"""

IN_FILE_CONST_OK = f"""
        val fgsType = {PHONE}
        ServiceCompat.startForeground(this, 1, notif, fgsType)
"""

IN_FILE_CONST_BAD = f"""
        val fgsType = {CAMERA}
        ServiceCompat.startForeground(this, 1, notif, fgsType)
"""

VARIABLE_UNION_OK = f"""
        val fgsType = {PHONE} or {DATA}
        ServiceCompat.startForeground(this, 1, notif, fgsType)
"""

CONDITIONAL_ZERO_BRANCH = f"""
        val fgsType = if (Build.VERSION.SDK_INT >= 34) {PHONE} else 0
        ServiceCompat.startForeground(this, 1, notif, fgsType)
"""

CONDITIONAL_ZERO_BRANCH_INLINE = f"""
        ServiceCompat.startForeground(
            this, 1, notif,
            if (Build.VERSION.SDK_INT >= 34) {PHONE} else 0
        )
"""

CONDITIONAL_CONST_ONLY = f"""
        val fgsType = if (Build.VERSION.SDK_INT >= 34) {PHONE} else {DATA}
        ServiceCompat.startForeground(this, 1, notif, fgsType)
"""

UNRESOLVABLE = """
        fun start(requestedType: Int) {
            ServiceCompat.startForeground(this, 1, notif, requestedType)
        }
"""

START_SERVICE = """
        startForegroundService(Intent(this, FixtureService::class.java))
"""

ALLOWLISTED_SOURCE = """\
package org.evensteven.phone.service

import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.ServiceCompat

class SipForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    fun restoreStatus() {
        val statusNotif = buildStatus()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            FgsTypePolicy.stateMask(FgsTypePolicy.State.REGISTRATION_IDLE, isVideoCall = false, hasCameraPermission = false) ?: 0
        } else 0
        runCatching {
            ServiceCompat.startForeground(this, STATUS_NOTIFICATION_ID, statusNotif, fgsType)
        }.isSuccess
    }

    fun ongoing() {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            FgsTypePolicy.stateMask(FgsTypePolicy.State.ACTIVE_VIDEO, isVideoCall = true, hasCameraPermission = true) ?: 0
        } else 0
        ServiceCompat.startForeground(service, ONGOING_FOREGROUND_NOTIFICATION_ID, callStyleNotif, fgsType)
    }

    fun restored() {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            FgsTypePolicy.stateMask(FgsTypePolicy.State.TEARDOWN_RESTORE, isVideoCall = false, hasCameraPermission = false) ?: 0
        } else 0
        ServiceCompat.startForeground(service, STATUS_NOTIFICATION_ID, statusNotif, fgsType)
    }
}
"""


def manifest(types, service="FixtureService"):
    type_attr = (
        ""
        if types is None
        else f'\n            android:foregroundServiceType="{types}"'
    )
    return MANIFEST.format(service=service, type_attr=type_attr)


def manifest_with_services(entries, package=None):
    """Build a manifest from (service_name, types_or_None) entries."""
    pkg_attr = f'\n    package="{package}"' if package else ""
    blocks = []
    for name, types in entries:
        type_attr = (
            ""
            if types is None
            else f'\n            android:foregroundServiceType="{types}"'
        )
        blocks.append(
            "        <service\n"
            f'            android:name="{name}"\n'
            f'            android:exported="false"{type_attr} />'
        )
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android"'
        f"{pkg_attr}>\n"
        "    <application>\n"
        + "\n".join(blocks)
        + "\n    </application>\n"
        "</manifest>\n"
    )


def service_source(body, name="FixtureService", package="org.evensteven.phone.service"):
    source = SERVICE.format(name=name, body=body)
    if package != "org.evensteven.phone.service":
        source = source.replace(
            "package org.evensteven.phone.service", f"package {package}", 1
        )
    return source


class CheckForegroundServiceTypesTests(unittest.TestCase):
    def run_checker(self, files, as_json=False):
        """files: {relative_path: text}. Returns (rc, stdout, stderr)."""
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            for rel, source in files.items():
                target = root / rel
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(source)
            cmd = [sys.executable, str(CHK), "--root", str(root)]
            if as_json:
                cmd.append("--json")
            r = subprocess.run(cmd, capture_output=True, text=True)
            return r.returncode, r.stdout, r.stderr

    def one(self, types, body, as_json=False):
        return self.run_checker(
            {
                MANIFEST_REL: manifest(types),
                KT_REL: service_source(body),
            },
            as_json=as_json,
        )

    # --- declared subset / undeclared --------------------------------

    def test_declared_subset_passes(self):
        rc, out, err = self.one("phoneCall|dataSync", DECLARED_SUBSET)
        self.assertEqual(rc, 0, out + err)
        self.assertIn("0 violation(s): 0 error, 0 warning, 0 allowlisted", out)

    def test_undeclared_type_fails(self):
        rc, out, err = self.one("phoneCall", UNDECLARED)
        self.assertEqual(rc, 1, out + err)
        self.assertIn("fgs-type-undeclared", out)
        self.assertIn("FOREGROUND_SERVICE_TYPE_CAMERA", out)
        self.assertIn("1 violation(s): 1 error, 0 warning, 0 allowlisted", out)

    def test_manifest_without_type_fails(self):
        rc, out, err = self.one(None, f"""
        ServiceCompat.startForeground(this, 1, notif, {PHONE})
""")
        self.assertEqual(rc, 1, out + err)
        self.assertIn("fgs-type-undeclared", out)
        self.assertIn("declared: none", out)

    # --- zero type ---------------------------------------------------

    def test_zero_type_call_site_fails(self):
        rc, out, err = self.one("phoneCall", ZERO_TYPE)
        self.assertEqual(rc, 1, out + err)
        self.assertIn("fgs-type-zero", out)
        self.assertIn("1 violation(s): 1 error, 0 warning, 0 allowlisted", out)

    def test_allowlisted_site_passes(self):
        rc, out, err = self.run_checker(
            {
                MANIFEST_REL: manifest("phoneCall", "SipForegroundService"),
                REAL_KT_REL: ALLOWLISTED_SOURCE,
            }
        )
        self.assertEqual(rc, 0, out + err)
        self.assertIn("0 violation(s): 0 error, 0 warning, 3 allowlisted", out)

    def test_allowlist_entry_not_stale_when_file_absent(self):
        # The in-code allowlist targets SipForegroundService.kt; a tree
        # without that file must not fail just because the entry is unused.
        rc, out, err = self.one("phoneCall", DECLARED_SUBSET.replace(DATA, PHONE))
        self.assertEqual(rc, 0, out + err)
        self.assertNotIn("stale-allowlist", out)

    # --- in-file constant / variable resolution ----------------------

    def test_in_file_constant_passes(self):
        rc, out, err = self.one("phoneCall", IN_FILE_CONST_OK)
        self.assertEqual(rc, 0, out + err)

    def test_in_file_constant_undeclared_fails(self):
        rc, out, err = self.one("phoneCall", IN_FILE_CONST_BAD)
        self.assertEqual(rc, 1, out + err)
        self.assertIn("fgs-type-undeclared", out)
        self.assertIn("FOREGROUND_SERVICE_TYPE_CAMERA", out)

    def test_single_variable_literal_union_passes(self):
        rc, out, err = self.one("phoneCall|dataSync", VARIABLE_UNION_OK)
        self.assertEqual(rc, 0, out + err)

    def test_conditional_zero_branch_variable_fails_as_zero(self):
        rc, out, err = self.one("phoneCall", CONDITIONAL_ZERO_BRANCH)
        self.assertEqual(rc, 1, out + err)
        self.assertIn("fgs-type-zero", out)
        self.assertIn(
            "1 violation(s): 1 error, 0 warning, 0 allowlisted", out
        )

    def test_conditional_zero_branch_inline_fails_as_zero(self):
        rc, out, err = self.one("phoneCall", CONDITIONAL_ZERO_BRANCH_INLINE)
        self.assertEqual(rc, 1, out + err)
        self.assertIn("fgs-type-zero", out)
        self.assertIn(
            "1 violation(s): 1 error, 0 warning, 0 allowlisted", out
        )

    def test_conditional_constant_only_passes(self):
        rc, out, err = self.one(
            "phoneCall|dataSync", CONDITIONAL_CONST_ONLY
        )
        self.assertEqual(rc, 0, out + err)
        self.assertIn("0 violation(s): 0 error, 0 warning", out)

    # --- FgsTypePolicy.stateMask recognizer (issue #2) ------------------

    def test_policy_mask_with_zero_branch_fails_as_zero(self):
        body = """
        val fgsType = if (Build.VERSION.SDK_INT >= 34) {
            FgsTypePolicy.stateMask(FgsTypePolicy.State.ACTIVE_VIDEO, isVideoCall = true, hasCameraPermission = true) ?: 0
        } else 0
        ServiceCompat.startForeground(this, 1, notif, fgsType)
"""
        rc, out, err = self.one("phoneCall|camera", body)
        self.assertEqual(rc, 1, out + err)
        self.assertIn("fgs-type-zero", out)
        self.assertNotIn("fgs-type-unresolved", out)

    def test_policy_mask_without_zero_branch_passes_when_declared(self):
        # No literal-0 branch here, so the conservative
        # DATA_SYNC|PHONE_CALL|CAMERA superset is audited against the
        # manifest: all declared passes.
        body = """
        ServiceCompat.startForeground(this, 1, notif, FgsTypePolicy.stateMask(FgsTypePolicy.State.ACTIVE_VIDEO, isVideoCall = true, hasCameraPermission = true) ?: 4)
"""
        rc, out, err = self.one("phoneCall|specialUse|camera", body)
        self.assertEqual(rc, 0, out + err)
        self.assertIn("0 violation(s): 0 error, 0 warning", out)
        self.assertNotIn("fgs-type-unresolved", out)

    def test_policy_mask_without_zero_branch_undeclared_camera_fails(self):
        body = """
        ServiceCompat.startForeground(this, 1, notif, FgsTypePolicy.stateMask(FgsTypePolicy.State.ACTIVE_VIDEO, isVideoCall = true, hasCameraPermission = true) ?: 4)
"""
        rc, out, err = self.one("phoneCall", body)
        self.assertEqual(rc, 1, out + err)
        self.assertIn("fgs-type-undeclared", out)
        self.assertIn("FOREGROUND_SERVICE_TYPE_CAMERA", out)

    # --- simple-name collisions / multi-manifest merge -----------------

    def test_same_simple_name_services_checked_against_own_package(self):
        manifest_text = manifest_with_services(
            [
                ("com.example.alpha.SharedNameService", "phoneCall"),
                ("com.example.beta.SharedNameService", "dataSync"),
            ]
        )
        alpha_rel = (
            "app/src/main/java/com/example/alpha/SharedNameService.kt"
        )
        beta_rel = (
            "app/src/main/java/com/example/beta/SharedNameService.kt"
        )
        bad_for_alpha = f"""
        ServiceCompat.startForeground(this, 1, notif, {DATA})
"""
        good_for_beta = f"""
        ServiceCompat.startForeground(this, 1, notif, {DATA})
"""
        rc, out, err = self.run_checker(
            {
                MANIFEST_REL: manifest_text,
                alpha_rel: service_source(
                    bad_for_alpha,
                    name="SharedNameService",
                    package="com.example.alpha",
                ),
                beta_rel: service_source(
                    good_for_beta,
                    name="SharedNameService",
                    package="com.example.beta",
                ),
            }
        )
        self.assertEqual(rc, 1, out + err)
        self.assertIn("fgs-type-undeclared", out)
        self.assertIn("com.example.alpha.SharedNameService", out)
        self.assertIn("FOREGROUND_SERVICE_TYPE_DATA_SYNC", out)
        self.assertIn("1 violation(s): 1 error, 0 warning", out)
        self.assertNotIn("com.example.beta.SharedNameService", out)

    def test_unqualified_same_simple_name_is_unresolved(self):
        manifest_text = manifest_with_services(
            [
                ("com.example.alpha.SharedNameService", "phoneCall"),
                ("com.example.beta.SharedNameService", "dataSync"),
            ]
        )
        unqualified_source = (
            "import android.app.Service\n"
            "import android.content.Intent\n"
            "import android.content.pm.ServiceInfo\n"
            "import android.os.IBinder\n"
            "import androidx.core.app.ServiceCompat\n\n"
            "class SharedNameService : Service() {\n"
            "    override fun onBind(intent: Intent?): IBinder? = null\n"
            "    override fun onStartCommand(intent: Intent?, flags: Int, "
            "startId: Int): Int {\n"
            "        ServiceCompat.startForeground(\n"
            f"            this, 1, notif, {PHONE}\n"
            "        )\n"
            "        return START_STICKY\n"
            "    }\n"
            "}\n"
        )
        rc, out, err = self.run_checker(
            {
                MANIFEST_REL: manifest_text,
                "app/src/main/java/SharedNameService.kt": unqualified_source,
            }
        )
        self.assertEqual(rc, 1, out + err)
        self.assertIn("fgs-service-unresolved", out)
        self.assertIn("ambiguous", out)
        self.assertIn("1 violation(s): 0 error, 1 warning", out)

    def test_multi_manifest_disjoint_types_union_accepted(self):
        first_manifest = manifest_with_services(
            [(".service.FixtureService", "phoneCall")],
            package="org.evensteven.phone",
        )
        second_manifest = manifest_with_services(
            [("org.evensteven.phone.service.FixtureService", "dataSync")]
        )
        rc, out, err = self.run_checker(
            {
                MANIFEST_REL: first_manifest,
                "shell/src/main/AndroidManifest.xml": second_manifest,
                KT_REL: service_source(
                    f"""
        ServiceCompat.startForeground(this, 1, notif, {PHONE} or {DATA})
"""
                ),
            }
        )
        self.assertEqual(rc, 0, out + err)
        self.assertIn("0 violation(s): 0 error, 0 warning", out)

    # --- unresolvable -------------------------------------------------

    def test_unresolvable_expression_warns_not_crash(self):
        rc, out, err = self.one("phoneCall", UNRESOLVABLE)
        self.assertEqual(rc, 1, out + err)
        self.assertIn("fgs-type-unresolved", out)
        self.assertIn("1 violation(s): 0 error, 1 warning, 0 allowlisted", out)
        self.assertNotIn("Traceback", out + err)

    # --- startForegroundService is scanned but type-free -------------

    def test_start_foreground_service_does_not_crash(self):
        rc, out, err = self.one("phoneCall", START_SERVICE)
        self.assertEqual(rc, 0, out + err)

    # --- json ---------------------------------------------------------

    def test_json_shape(self):
        rc, out, err = self.one("phoneCall", UNDECLARED, as_json=True)
        self.assertEqual(rc, 1, err)
        payload = json.loads(out)
        self.assertEqual(len(payload["findings"]), 1)
        finding = payload["findings"][0]
        self.assertEqual(finding["rule"], "fgs-type-undeclared")
        self.assertEqual(finding["severity"], "error")
        self.assertEqual(finding["path"], KT_REL)
        self.assertGreater(finding["line"], 0)
        self.assertEqual(payload["summary"]["errors"], 1)
        self.assertEqual(payload["summary"]["warnings"], 0)
        self.assertEqual(payload["summary"]["allowlisted"], 0)

    # --- usage / IO errors --------------------------------------------

    def test_missing_root_exit2(self):
        r = subprocess.run(
            [sys.executable, str(CHK), "--root", "/definitely/missing-fgs-root"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)

    def test_no_manifest_exit2(self):
        rc, out, err = self.run_checker({KT_REL: service_source("")})
        self.assertEqual(rc, 2, out + err)
        self.assertIn("no AndroidManifest.xml", err)

    def test_no_kotlin_exit2(self):
        rc, out, err = self.run_checker({MANIFEST_REL: manifest("phoneCall")})
        self.assertEqual(rc, 2, out + err)
        self.assertIn("no Kotlin files", err)

    def test_unparsable_source_exit2(self):
        rc, out, err = self.one("phoneCall", "        if (notif")
        self.assertEqual(rc, 2, out + err)
        self.assertIn("unparsable", err)

    # --- real packet tree ---------------------------------------------

    def test_real_tree_conditional_zero_sites_allowlisted(self):
        # Decision (coordinator, #2 prep): the ``fgsType`` conditionals
        # in SipForegroundService.kt pass literal 0 only in the pre-API-34
        # else branch (foreground service types do not exist below Android
        # 14), so all zero sites are allowlisted (the ongoing-call
        # one three times: with/without the microphone bit and the
        # camera-refusal retry with/without the camera bit; #2 fix round)
        # with reasons and the real tree is clean. The API 34+ branches pass
        # explicit types and remain audited by fgs-type-undeclared.
        r = subprocess.run(
            [sys.executable, str(CHK), "--root", str(REPO_ROOT)],
            capture_output=True,
            text=True,
        )
        out = r.stdout + r.stderr
        self.assertEqual(r.returncode, 0, out)
        self.assertIn(
            "0 violation(s): 0 error, 0 warning, 5 allowlisted", out
        )
        self.assertNotIn("fgs-type-zero", out)
        self.assertNotIn("fgs-type-undeclared", out)


if __name__ == "__main__":
    unittest.main(verbosity=2)
