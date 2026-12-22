import contextlib
import io
import tempfile
import unittest
import zipfile
from pathlib import Path

import check_lab_absent as check


class CheckLabAbsentTest(unittest.TestCase):
    def run_check(self, release, control=None):
        with tempfile.TemporaryDirectory() as tmp:
            args = []
            for name, entries in (("control", control), ("release", release)):
                if entries is None:
                    continue
                path = str(Path(tmp, name + ".apk"))
                with zipfile.ZipFile(path, "w") as archive:
                    for entry, data in entries.items():
                        archive.writestr(entry, data)
                args += ["--control", path] if name == "control" else [path]
            with contextlib.redirect_stdout(io.StringIO()):
                return check.main(args)

    def test_clean_release_with_complete_control_passes(self):
        control = {"classes.dex": "\0".join(check.MARKERS)}
        self.assertEqual(0, self.run_check({"classes.dex": "x"}, control))

    def test_each_marker_in_any_dex_fails(self):
        for marker in check.MARKERS:
            entries = {"classes.dex": "x", "base/dex/classes2.dex": "a" + marker}
            self.assertEqual(1, self.run_check(entries), marker)

    def test_receiver_in_utf16_manifest_fails(self):
        manifest = check.MARKERS[0].encode("utf-16-le")
        entries = {"classes.dex": "x", "AndroidManifest.xml": manifest}
        self.assertEqual(1, self.run_check(entries))

    def test_control_without_a_marker_fails(self):
        control = {"classes.dex": "\0".join(check.MARKERS[1:])}
        self.assertEqual(1, self.run_check({"classes.dex": "x"}, control))

    def test_artifact_without_dex_is_an_error(self):
        self.assertEqual(2, self.run_check({"readme": "x"}))


if __name__ == "__main__":
    unittest.main()
