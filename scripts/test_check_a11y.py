"""Tests for check_a11y.py (hermetic tempfile fixtures, stdlib only)."""

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
CHK = HERE / "check_a11y.py"
REPO_ROOT = HERE.parent

REL = "app/src/main/java/org/evensteven/phone/ui/Fixture.kt"
SHELL_REL = "shell-ui/src/main/java/org/evensteven/shell/ui/Fixture.kt"

UNLABELED = """\
@Composable
fun F(onRetry: () -> Unit) {
    IconButton(onClick = onRetry, modifier = Modifier.size(48.dp)) {
        Icon(Icons.Rounded.Refresh, contentDescription = null)
    }
}
"""

LABELED = """\
@Composable
fun F(go: () -> Unit) {
    IconButton(onClick = go) {
        Icon(
            Icons.Rounded.Refresh,
            contentDescription = stringResource(R.string.retry)
        )
    }
}
"""

SEMANTICS = """\
@Composable
fun F(go: () -> Unit) {
    IconButton(
        onClick = go,
        modifier = Modifier.semantics { contentDescription = "Retry" }
    ) {
        Icon(Icons.Rounded.Refresh, contentDescription = null)
    }
}
"""

CLEAR_SEMANTICS = """\
@Composable
fun F(go: () -> Unit) {
    IconButton(onClick = go) {
        Icon(
            Icons.Rounded.Refresh,
            contentDescription = null,
            modifier = Modifier.clearAndSetSemantics { }
        )
    }
}
"""

CLICKABLE_UNLABELED = """\
@Composable
fun F(go: () -> Unit) {
    Box(modifier = Modifier.clickable { go() }) {
        Icon(Icons.Rounded.Refresh, contentDescription = null)
    }
}
"""

CLICKABLE_NESTED_TEXT = """\
@Composable
fun F(go: () -> Unit) {
    Box(modifier = Modifier.clickable { go() }) {
        Row {
            Column {
                Text("Retry")
            }
        }
    }
}
"""

CLICKABLE_SIBLING_TEXT = """\
@Composable
fun F(go: () -> Unit) {
    Box(modifier = Modifier.clickable { go() }) {
        Icon(Icons.Rounded.Refresh, contentDescription = null)
    }
    Text("sibling label outside the clickable block")
}
"""

CLICKABLE_SEMANTICS = """\
@Composable
fun F(go: () -> Unit) {
    Box(
        modifier = Modifier
            .semantics { contentDescription = "Retry" }
            .clickable { go() }
    ) {
        Icon(Icons.Rounded.Refresh, contentDescription = null)
    }
}
"""

TOUCH_TARGET = """\
@Composable
fun F(go: () -> Unit) {
    IconButton(onClick = go, modifier = Modifier.size(32.dp)) {
        Icon(
            Icons.Rounded.Refresh,
            contentDescription = stringResource(R.string.retry),
            modifier = Modifier.size(16.dp)
        )
    }
}
"""

INNER_ICON_SIZE_ONLY = """\
@Composable
fun F(go: () -> Unit) {
    IconButton(onClick = go) {
        Icon(
            Icons.Rounded.Refresh,
            contentDescription = stringResource(R.string.retry),
            modifier = Modifier.size(16.dp)
        )
    }
}
"""

INFO_RULES = """\
@Composable
fun F(go: () -> Unit) {
    Button(onClick = go, modifier = Modifier.height(58.dp)) {
        Text(text = "Answer", fontSize = 54.sp, maxLines = 1)
    }
}
"""

TYPOGRAPHY_COPY = """\
@Composable
fun F() {
    Text(
        text = "Answer",
        style = MaterialTheme.typography.bodyLarge.copy(fontSize = 20.sp)
    )
}
"""


class CheckA11yTests(unittest.TestCase):
    def run_checker(self, files=None, allowlist=""):
        """files: {relative_path: kotlin_source}. Returns (rc, combined output)."""
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            for rel, source in (files or {}).items():
                target = root / rel
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(source)
            cmd = [sys.executable, str(CHK), "--root", str(root)]
            if allowlist is None:
                cmd += ["--allowlist", str(root / "missing-allowlist.txt")]
            else:
                allow_path = root / "scripts" / "a11y_allowlist.txt"
                allow_path.parent.mkdir(parents=True, exist_ok=True)
                allow_path.write_text(allowlist)
            r = subprocess.run(cmd, capture_output=True, text=True)
            return r.returncode, r.stdout + r.stderr

    def one(self, source, allowlist=""):
        return self.run_checker({REL: source}, allowlist=allowlist)

    # --- iconbutton-unlabeled ------------------------------------

    def test_iconbutton_unlabeled_error(self):
        rc, out = self.one(UNLABELED)
        self.assertEqual(rc, 1, out)
        self.assertIn("iconbutton-unlabeled", out)
        self.assertIn("1 violation(s): 1 error, 0 warning, 0 allowlisted", out)

    def test_iconbutton_labeled_passes(self):
        rc, out = self.one(LABELED)
        self.assertEqual(rc, 0, out)
        self.assertIn("0 violation(s): 0 error, 0 warning, 0 allowlisted", out)

    def test_iconbutton_semantics_passes(self):
        rc, out = self.one(SEMANTICS)
        self.assertEqual(rc, 0, out)
        self.assertNotIn("iconbutton-unlabeled", out)

    def test_iconbutton_clear_and_set_semantics_passes(self):
        rc, out = self.one(CLEAR_SEMANTICS)
        self.assertEqual(rc, 0, out)
        self.assertNotIn("iconbutton-unlabeled", out)

    def test_allowlisted_passes(self):
        rc, out = self.one(
            UNLABELED,
            allowlist=f"iconbutton-unlabeled {REL}:onRetry # tracked debt: test\n",
        )
        self.assertEqual(rc, 0, out)
        self.assertIn("0 violation(s): 0 error, 0 warning, 1 allowlisted", out)

    # --- allowlist handling ----------------------------------------

    def test_stale_allowlist_fails(self):
        rc, out = self.one(
            LABELED,
            allowlist=f"iconbutton-unlabeled {REL}:onRetry # tracked but absent\n",
        )
        self.assertEqual(rc, 1, out)
        self.assertIn("stale-allowlist", out)

    def test_malformed_allowlist_exit2(self):
        rc, out = self.one(
            UNLABELED,
            allowlist=f"iconbutton-unlabeled {REL}:onRetry\n",
        )
        self.assertEqual(rc, 2, out)
        self.assertIn("malformed", out)

    def test_missing_allowlist_exit2(self):
        rc, out = self.run_checker({REL: LABELED}, allowlist=None)
        self.assertEqual(rc, 2, out)

    # --- clickable-unlabeled ---------------------------------------

    def test_clickable_unlabeled_warning(self):
        rc, out = self.one(CLICKABLE_UNLABELED)
        self.assertEqual(rc, 1, out)
        self.assertIn("clickable-unlabeled", out)
        self.assertIn("1 violation(s): 0 error, 1 warning, 0 allowlisted", out)

    def test_clickable_nested_text_passes(self):
        rc, out = self.one(CLICKABLE_NESTED_TEXT)
        self.assertEqual(rc, 0, out)
        self.assertNotIn("clickable-unlabeled", out)

    def test_clickable_semantics_passes(self):
        rc, out = self.one(CLICKABLE_SEMANTICS)
        self.assertEqual(rc, 0, out)
        self.assertNotIn("clickable-unlabeled", out)

    def test_sibling_label_does_not_suppress(self):
        # Balanced-block correctness: the Text after the Box is a
        # sibling, not part of the clickable's enclosing block.
        rc, out = self.one(CLICKABLE_SIBLING_TEXT)
        self.assertEqual(rc, 1, out)
        self.assertIn("clickable-unlabeled", out)

    # --- touch-target ----------------------------------------------

    def test_touch_target_warning(self):
        rc, out = self.one(TOUCH_TARGET)
        self.assertEqual(rc, 1, out)
        self.assertIn("touch-target", out)
        # Only the 32dp IconButton size counts; the 16dp inner icon
        # glyph size in the trailing lambda must not double-count.
        self.assertEqual(out.count("touch-target"), 1, out)

    def test_inner_icon_size_not_counted(self):
        rc, out = self.one(INNER_ICON_SIZE_ONLY)
        self.assertEqual(rc, 0, out)
        self.assertNotIn("touch-target", out)

    # --- info rules --------------------------------------------------

    def test_info_rules_exit0(self):
        rc, out = self.one(INFO_RULES)
        self.assertEqual(rc, 0, out)
        self.assertIn("fixed-font-size", out)
        self.assertIn("maxlines-truncation", out)
        self.assertIn("0 violation(s): 0 error, 0 warning, 0 allowlisted", out)
        self.assertIn("2 info finding(s)", out)

    def test_typography_copy_fontsize_exempt(self):
        rc, out = self.one(TYPOGRAPHY_COPY)
        self.assertEqual(rc, 0, out)
        self.assertNotIn("fixed-font-size", out)

    # --- usage / IO errors -----------------------------------------

    def test_missing_root_exit2(self):
        r = subprocess.run(
            [sys.executable, str(CHK), "--root", "/definitely/missing-a11y-root"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)

    def test_unparsable_source_exit2(self):
        rc, out = self.one("@Composable\nfun F() { Box(\n")
        self.assertEqual(rc, 2, out)
        self.assertIn("unparsable", out)

    def test_shell_discovery(self):
        rc, out = self.run_checker({SHELL_REL: UNLABELED})
        self.assertEqual(rc, 1, out)
        self.assertIn("iconbutton-unlabeled", out)
        self.assertIn("shell-ui/src/main", out)

    # --- real tree ---------------------------------------------------

    def test_real_tree_passes(self):
        r = subprocess.run(
            [sys.executable, str(CHK), "--root", str(REPO_ROOT)],
            capture_output=True,
            text=True,
        )
        out = r.stdout + r.stderr
        self.assertEqual(r.returncode, 0, out)
        self.assertIn("0 violation(s): 0 error, 0 warning,", out)


if __name__ == "__main__":
    unittest.main(verbosity=2)
