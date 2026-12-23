"""The UI catalog cites sites by anchor: moved lines pass, new controls fail."""

import contextlib
import io
import json
import subprocess
import tempfile
import unittest
from pathlib import Path

from build_ui_catalog import REQUIRED, Tree, main, merge_partial

KT = "app/src/main/java/demo/Screen.kt"
SOURCE = """package demo

fun Screen(onSave: () -> Unit, onPick: () -> Unit) {
    Button(onClick = onSave) { Text("save") }
    DropdownMenuItem(onClick = onPick)
}
"""
SAVE = f"{KT}#`Screen|call:Button|onClick=onSave`"
PICK = f"{KT}#`Screen|call:DropdownMenuItem|onClick=onPick`"


def entry(eid, ref):
    e = {k: "x" for k in REQUIRED}
    e.update(id=eid, label={}, states=[], actions=["tap"], codeRef=ref,
             sourceRef=f"{KT}#`Screen`", dataRef=f"{KT}#`Screen`")
    return e


class AnchorTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.source = self.root / KT
        self.partial = self.root / "docs/remote-api/partials/demo.json"
        for f in (self.source, self.partial):
            f.parent.mkdir(parents=True)
        self.source.write_text(SOURCE)
        self.write(entry("save", SAVE), entry("pick", PICK))

    def write(self, *entries):
        self.partial.write_text(
            json.dumps({"area": "demo", "entries": list(entries)}, indent=2) + "\n")

    def run_tool(self, mode="--check"):
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            rc = main(["--root", str(self.root), mode])
        return rc, out.getvalue()

    def edit(self, old, new):
        self.source.write_text(self.source.read_text().replace(old, new))

    def assert_clean(self):
        rc, out = self.run_tool()
        self.assertEqual(rc, 0, out)

    def assert_fails(self, needle):
        rc, out = self.run_tool()
        self.assertEqual(rc, 1, out)
        self.assertIn(needle, out)

    def test_shifting_lines_passes(self):
        self.assert_clean()
        self.edit("package demo\n", "package demo\n" + "\n// moved\n" * 40)
        self.edit("    DropdownMenuItem", "    val spacer = 1\n\n    DropdownMenuItem")
        self.assert_clean()

    def test_new_button_in_cited_function_fails(self):
        self.edit("    DropdownMenuItem", "    Button(onClick = onPick) {}\n    DropdownMenuItem")
        self.assert_fails("add " + f"{KT}#`Screen|call:Button|onClick=onPick`")

    def test_identical_second_button_fails(self):
        self.edit("    DropdownMenuItem", "    Button(onClick = onSave) {}\n    DropdownMenuItem")
        self.assert_fails(f"{KT}#`Screen|call:Button|onClick=onSave~2`")

    def test_identical_sites_are_told_apart_by_testtag(self):
        self.edit("    DropdownMenuItem",
                  '    Button(onClick = onSave, modifier = Modifier.testTag("again")) {}\n'
                  "    DropdownMenuItem")
        self.assert_fails(f"{KT}#`Screen|call:Button|onClick=onSave~tag=again`")

    def test_new_switch_without_onclick_fails(self):
        self.edit("    DropdownMenuItem", "    Switch(checked = true, onCheckedChange = {})\n    DropdownMenuItem")
        self.assert_fails("call:Switch")

    def test_function_anchor_does_not_cover_a_site(self):
        self.write(entry("save", f"{KT}#`Screen`"), entry("pick", PICK))
        self.assert_fails("uncovered interactive site")

    def test_line_number_refs_are_rejected(self):
        self.write(entry("save", f"{KT}:4"), entry("pick", PICK))
        self.assert_fails("line number ref")

    def test_convert_rewrites_line_refs_and_is_idempotent(self):
        save = entry("save", f"{KT}:4")
        save.update(conditions="shown always (line 4); see (:5)", dataRef=f"{KT}:3,5")
        self.write(save)  # the menu item has no entry; it is within 8 lines
        rc, out = self.run_tool("--convert")
        self.assertEqual(rc, 0, out)
        converted = self.partial.read_text()
        self.assertIn(SAVE, converted)
        self.assertIn(PICK, converted)
        self.assertNotIn("line 4", converted)
        self.assertEqual(self.run_tool("--convert")[0], 0)
        self.assertEqual(self.partial.read_text(), converted)

    def test_convert_finishes_a_conflicted_merge(self):
        self.check_conflicted_merge(into="feature")

    def test_convert_merges_line_refs_into_an_anchored_branch(self):
        self.check_conflicted_merge(into="main")

    def git(self, *args):
        subprocess.run(["git", "-C", str(self.root), "-c", "user.name=t",
                        "-c", "user.email=t@t", "-c", "commit.gpgsign=false", *args],
                       check=False, capture_output=True)

    def test_convert_fails_while_a_conflict_is_left(self):
        git = self.git
        git("init", "-q", "-b", "main")
        self.write(entry("save", SAVE), entry("pick", PICK))
        git("add", "-A")
        git("commit", "-qm", "base")
        git("checkout", "-qb", "feature")
        git("rm", "-q", str(self.partial))
        git("commit", "-qm", "gone")
        git("checkout", "-q", "main")
        self.write(dict(entry("save", SAVE), role="new"), entry("pick", PICK))
        git("commit", "-qam", "edit")
        git("checkout", "-q", "feature")
        git("merge", "main")
        rc, out = self.run_tool("--convert")
        self.assertIn("deleted on one side; resolve by hand", out)
        self.assertEqual(rc, 1, out)

    def check_conflicted_merge(self, into):
        git = self.git
        git("init", "-q", "-b", "main")
        self.write(entry("save", f"{KT}:4"), entry("pick", f"{KT}:5"))
        git("add", "-A")
        git("commit", "-qm", "base")
        git("checkout", "-qb", "feature")
        mine = entry("save", f"{KT}:5")  # re-pinned line, and a real edit
        mine["role"] = "changed here"
        mine["dataSource"] = None
        self.edit("fun Screen", "\nfun Screen")
        self.write(mine, entry("pick", f"{KT}:6"))
        git("commit", "-qam", "feature")
        git("checkout", "-q", "main")
        theirs = entry("save", SAVE)
        theirs["dataSource"] = None
        self.write(theirs, entry("pick", PICK))
        git("commit", "-qam", "anchors")
        git("checkout", "-q", into)
        git("merge", "main" if into == "feature" else "feature")
        self.assertIn("<<<<<<<", self.partial.read_text())
        rc, out = self.run_tool("--convert")
        self.assertEqual(rc, 0, out)
        first = json.loads(self.partial.read_text())["entries"][0]
        self.assertEqual((first["codeRef"], first["role"]), (SAVE, "changed here"))
        self.assertIn("dataSource", first)


class MergeNotes(unittest.TestCase):
    """Nothing a side wrote is dropped without a line in the output."""

    def merge(self, base, ours, theirs):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / KT
            source.parent.mkdir(parents=True)
            source.write_text(SOURCE)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                merged = merge_partial(Tree(Path(tmp)), *({"entries": e} for e in (base, ours, theirs)))
        return merged["entries"], out.getvalue()

    def test_dropped_text_is_printed(self):
        sides = [dict(entry("save", SAVE), role=role) for role in ("old", "mine", "yours")]
        entries, out = self.merge(*([e] for e in sides))
        self.assertEqual(entries[0]["role"], "mine")
        self.assertIn('save: both sides changed: role: kept "mine", dropped "yours"', out)

    def test_deleted_here_changed_there_is_printed(self):
        base, changed = entry("save", SAVE), dict(entry("save", SAVE), role="yours")
        entries, out = self.merge([base], [], [changed])
        self.assertEqual(entries, [changed])
        self.assertIn("save: deleted on one side, changed on the other", out)
        self.assertEqual(self.merge([base], [], [base]), ([], ""))

    def test_dropped_stale_ref_is_printed(self):
        gone = f"{KT}#`Gone`"
        base = entry("save", SAVE)
        entries, out = self.merge([base], [base], [dict(base, codeRefAlso=[PICK, gone])])
        self.assertEqual(entries[0]["codeRefAlso"], [PICK])
        self.assertIn(f"save: stale ref dropped: codeRefAlso: {gone}", out)
        entries, out = self.merge([base], [base], [dict(base, codeRef=gone)])
        self.assertEqual(entries[0]["codeRef"], SAVE)
        self.assertIn("save: stale ref dropped: codeRef", out)

    def test_changed_or_removed_ref_is_printed(self):
        base = entry("save", SAVE)
        entries, out = self.merge([base], [dict(base, codeRef=PICK)], [base])
        self.assertEqual(entries[0]["codeRef"], SAVE)
        self.assertIn(f"save: changed ref dropped: codeRef: kept \"{SAVE}\", dropped \"{PICK}\"", out)
        two = dict(base, codeRefAlso=[PICK])
        entries, out = self.merge([two], [base], [two])
        self.assertEqual(entries[0]["codeRefAlso"], [PICK])
        self.assertIn(f"save: ref removed on one side, kept: codeRefAlso: {PICK}", out)
        self.assertEqual(self.merge([two], [two], [two])[1], "")


if __name__ == "__main__":
    unittest.main()
