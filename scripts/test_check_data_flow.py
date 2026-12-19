#!/usr/bin/env python3
"""Hermetic tests for scripts/check_data_flow.py (issue #4)."""

from __future__ import annotations

import io
import os
import stat
import subprocess
import sys
import tempfile
import textwrap
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

SCRIPT = Path(__file__).with_name("check_data_flow.py")


def load_module():
    import importlib.util

    spec = importlib.util.spec_from_file_location("check_data_flow", SCRIPT)
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    # Dataclasses (and typing helpers) expect the module to be registered.
    sys.modules[spec.name] = mod
    spec.loader.exec_module(mod)
    return mod


def write(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(textwrap.dedent(content), encoding="utf-8")


MANIFEST_TEMPLATE = """\
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="org.example.app">
{permissions}
    <application android:label="Example">
{components}
    </application>
</manifest>
"""

DOC_TEMPLATE = """\
# Data flow

## Permissions

{permissions}

## Components

{components}
"""


def make_manifest(
    *,
    permissions: list[str] | None = None,
    components: list[tuple[str, str]] | None = None,
) -> str:
    perms = ""
    for name in permissions or []:
        perms += f'    <uses-permission android:name="{name}" />\n'
    comps = ""
    for tag, name in components or []:
        comps += f'        <{tag} android:name="{name}" />\n'
    return MANIFEST_TEMPLATE.format(permissions=perms, components=comps)


def make_doc(*, permissions: list[str] | None = None, components: list[str] | None = None) -> str:
    perms = ""
    for p in permissions or []:
        perms += f"- {p}\n"
    comps = ""
    for c in components or []:
        comps += f"- {c}\n"
    return DOC_TEMPLATE.format(permissions=perms, components=comps)


class CheckDataFlowTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.mod = load_module()

    def make_tree(
        self,
        root: Path,
        *,
        app_manifest: str | None = None,
        shell_manifest: str | None = None,
        shell_manifest_path: str = "shell/src/main/AndroidManifest.xml",
        doc: str | None = None,
        omit_doc: bool = False,
        omit_manifest: bool = False,
    ) -> Path:
        if not omit_manifest and app_manifest is not None:
            write(root / "app/src/main/AndroidManifest.xml", app_manifest)
        if shell_manifest is not None:
            write(root / shell_manifest_path, shell_manifest)
        if not omit_doc and doc is not None:
            write(root / "docs/DATA-FLOW.md", doc)
        return root

    def run_check(self, root: Path) -> tuple[int, str, str]:
        out = io.StringIO()
        err = io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = self.mod.main(["--root", str(root)])
        return code, out.getvalue(), err.getvalue()

    def run_cli(self, *args: str, cwd: Path | None = None) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [sys.executable, str(SCRIPT), *args],
            cwd=cwd,
            capture_output=True,
            text=True,
            check=False,
        )

    def test_clean_tree_passes(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.make_tree(
                root,
                app_manifest=make_manifest(
                    permissions=["android.permission.INTERNET"],
                    components=[("service", ".service.SipForegroundService")],
                ),
                doc=make_doc(
                    permissions=["android.permission.INTERNET"],
                    components=["SipForegroundService"],
                ),
            )
            code, out, err = self.run_check(root)
        self.assertEqual(code, 0, msg=out + err)
        self.assertIn("0 finding(s): 0 fail, 0 warn", out)
        self.assertEqual(err, "")

    def test_undeclared_permission_in_manifest_fails(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.make_tree(
                root,
                app_manifest=make_manifest(
                    permissions=["android.permission.RECORD_AUDIO"],
                    components=[],
                ),
                doc=make_doc(permissions=[], components=[]),
            )
            code, out, err = self.run_check(root)
        self.assertEqual(code, 1, msg=out + err)
        self.assertIn("undeclared-in-doc", out)
        self.assertIn("android.permission.RECORD_AUDIO", out)
        self.assertIn("app/src/main/AndroidManifest.xml:", out)
        self.assertIn("1 fail", out)

    def test_undeclared_component_in_manifest_fails(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.make_tree(
                root,
                app_manifest=make_manifest(
                    permissions=[],
                    components=[("receiver", ".push.UnifiedPushReceiver")],
                ),
                doc=make_doc(permissions=[], components=[]),
            )
            code, out, err = self.run_check(root)
        self.assertEqual(code, 1, msg=out + err)
        self.assertIn("undeclared-in-doc", out)
        self.assertIn("UnifiedPushReceiver", out)
        self.assertIn("1 fail", out)

    def test_doc_only_permission_warns(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.make_tree(
                root,
                app_manifest=make_manifest(permissions=[], components=[]),
                doc=make_doc(permissions=["android.permission.CAMERA"], components=[]),
            )
            code, out, err = self.run_check(root)
        self.assertEqual(code, 1, msg=out + err)
        self.assertIn("doc-only-mention", out)
        self.assertIn("android.permission.CAMERA", out)
        self.assertIn("docs/DATA-FLOW.md:", out)
        self.assertIn("0 fail, 1 warn", out)

    def test_doc_only_component_warns(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.make_tree(
                root,
                app_manifest=make_manifest(permissions=[], components=[]),
                doc=make_doc(permissions=[], components=["GhostActivity"]),
            )
            code, out, err = self.run_check(root)
        self.assertEqual(code, 1, msg=out + err)
        self.assertIn("doc-only-mention", out)
        self.assertIn("GhostActivity", out)
        self.assertIn("warn", out)

    def test_platform_class_mentions_do_not_warn(self):
        # Inventory prose legitimately references platform Telecom abstract
        # classes (ConnectionService/InCallService/CallScreeningService);
        # those are not app components and must not warn.
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            doc = make_doc(
                permissions=[],
                components=["SipForegroundService"],
            ) + (
                "The self-managed VoIP ConnectionService and the system "
                "InCallService and CallScreeningService are platform APIs.\n"
            )
            self.make_tree(
                root,
                app_manifest=make_manifest(
                    permissions=[],
                    components=[("service", ".service.SipForegroundService")],
                ),
                doc=doc,
            )
            code, out, err = self.run_check(root)
        self.assertEqual(code, 0, msg=out + err)
        self.assertNotIn("doc-only-mention", out)

    def test_comment_only_mention_does_not_count_as_documented(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            doc = """\
            # Data flow
            <!-- android.permission.RECORD_AUDIO -->
            <!-- SipForegroundService -->
            """
            self.make_tree(
                root,
                app_manifest=make_manifest(
                    permissions=["android.permission.RECORD_AUDIO"],
                    components=[("service", ".service.SipForegroundService")],
                ),
                doc=doc,
            )
            code, out, err = self.run_check(root)
        self.assertEqual(code, 1, msg=out + err)
        # The manifest items should be reported as undocumented because the
        # only mentions are inside an HTML comment.
        self.assertIn("undeclared-in-doc", out)
        self.assertIn("android.permission.RECORD_AUDIO", out)
        self.assertIn("SipForegroundService", out)
        # The comment-stripped doc must not produce doc-only-mention warnings.
        self.assertNotIn("doc-only-mention", out)

    def test_scans_shell_module_manifest(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            # App manifest is clean/doc'd, shell manifest introduces an
            # undocumented permission.
            self.make_tree(
                root,
                app_manifest=make_manifest(permissions=[], components=[]),
                shell_manifest=make_manifest(
                    permissions=["android.permission.ACCESS_NETWORK_STATE"],
                    components=[],
                ),
                doc=make_doc(permissions=[], components=[]),
            )
            code, out, err = self.run_check(root)
        self.assertEqual(code, 1, msg=out + err)
        self.assertIn("shell/src/main/AndroidManifest.xml:", out)
        self.assertIn("android.permission.ACCESS_NETWORK_STATE", out)

    def test_scans_feature_push_android_manifest(self):
        # #19 slice 2 moved the push receiver/service out of the app
        # manifest; their library manifest stays in the inventory scope.
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.make_tree(
                root,
                app_manifest=make_manifest(permissions=[], components=[]),
                doc=make_doc(permissions=[], components=[]),
            )
            write(
                root / "feature-push-android/src/main/AndroidManifest.xml",
                make_manifest(
                    permissions=["android.permission.ACCESS_NETWORK_STATE"],
                    components=[],
                ),
            )
            code, out, err = self.run_check(root)
        self.assertEqual(code, 1, msg=out + err)
        self.assertIn("feature-push-android/src/main/AndroidManifest.xml:", out)
        self.assertIn("android.permission.ACCESS_NETWORK_STATE", out)

    def test_discovers_shell_variant_manifest_paths(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.make_tree(
                root,
                app_manifest=make_manifest(permissions=[], components=[]),
                shell_manifest=make_manifest(
                    permissions=[],
                    components=[("activity", ".ui.ShellSettingsActivity")],
                ),
                shell_manifest_path="shell-settings/src/main/AndroidManifest.xml",
                doc=make_doc(permissions=[], components=[]),
            )
            code, out, err = self.run_check(root)
        self.assertEqual(code, 1, msg=out + err)
        self.assertIn("shell-settings/src/main/AndroidManifest.xml:", out)
        self.assertIn("ShellSettingsActivity", out)

    def test_missing_doc_is_usage_error(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.make_tree(
                root,
                app_manifest=make_manifest(permissions=[], components=[]),
                doc=None,
                omit_doc=True,
            )
            code, out, err = self.run_check(root)
        self.assertEqual(code, 2)
        self.assertEqual(out, "")
        self.assertIn("DATA-FLOW.md", err)

    def test_missing_manifest_is_usage_error(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            # No manifests at all in scope.
            self.make_tree(
                root,
                app_manifest=None,
                omit_manifest=True,
                doc=make_doc(permissions=[], components=[]),
            )
            code, out, err = self.run_check(root)
        self.assertEqual(code, 2)
        self.assertEqual(out, "")
        self.assertIn("AndroidManifest.xml", err)

    def test_missing_root_is_usage_error(self):
        missing = Path(tempfile.gettempdir()) / "no-such-check-data-flow-root"
        code, out, err = self.run_check(missing)
        self.assertEqual(code, 2)
        self.assertEqual(out, "")
        self.assertIn("root", err.lower())

    def test_malformed_manifest_is_usage_error(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            write(root / "app/src/main/AndroidManifest.xml", "<manifest><oops></manifest>")
            write(root / "docs/DATA-FLOW.md", "# Data flow\n")
            code, out, err = self.run_check(root)
        self.assertEqual(code, 2)
        self.assertEqual(out, "")
        self.assertIn("unparsable", err.lower())

    def test_unreadable_manifest_is_usage_error(self):
        if os.name == "nt" or (hasattr(os, "geteuid") and os.geteuid() == 0):
            self.skipTest("chmod-based unreadable file test not reliable here")
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            manifest = root / "app/src/main/AndroidManifest.xml"
            self.make_tree(
                root,
                app_manifest=make_manifest(permissions=[], components=[]),
                doc=make_doc(permissions=[], components=[]),
            )
            os.chmod(manifest, 0)
            try:
                code, out, err = self.run_check(root)
            finally:
                os.chmod(manifest, stat.S_IRUSR | stat.S_IWUSR)
        self.assertEqual(code, 2)
        self.assertEqual(out, "")
        self.assertIn("unreadable", err.lower())

    def test_component_mentioned_by_simple_class_name_passes(self):
        # Manifest uses FQCN; doc mentions simple class name only.
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.make_tree(
                root,
                app_manifest=make_manifest(
                    permissions=[],
                    components=[("service", "org.evensteven.phone.service.SipForegroundService")],
                ),
                doc=make_doc(permissions=[], components=["SipForegroundService"]),
            )
            code, out, err = self.run_check(root)
        self.assertEqual(code, 0, msg=out + err)

    def test_cli_exit_codes(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.make_tree(
                root,
                app_manifest=make_manifest(
                    permissions=["android.permission.INTERNET"],
                    components=[],
                ),
                doc=make_doc(permissions=["android.permission.INTERNET"], components=[]),
            )
            ok = self.run_cli("--root", str(root))
            self.assertEqual(ok.returncode, 0, msg=ok.stdout + ok.stderr)
            self.assertIn("0 finding(s)", ok.stdout)

            # Introduce a failure.
            self.make_tree(
                root,
                app_manifest=make_manifest(
                    permissions=["android.permission.INTERNET", "android.permission.CAMERA"],
                    components=[],
                ),
                doc=make_doc(permissions=["android.permission.INTERNET"], components=[]),
            )
            bad = self.run_cli("--root", str(root))
            self.assertEqual(bad.returncode, 1, msg=bad.stdout + bad.stderr)
            self.assertIn("undeclared-in-doc", bad.stdout)

            missing = self.run_cli("--root", str(root / "nope"))
            self.assertEqual(missing.returncode, 2)
            self.assertNotEqual(missing.stderr, "")


if __name__ == "__main__":
    unittest.main()
