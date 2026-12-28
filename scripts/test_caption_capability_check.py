#!/usr/bin/env python3
"""Host tests of caption-capability-check.py: no phone, no adb."""
import importlib.util
import pathlib
import tempfile
import unittest
import zipfile
from types import SimpleNamespace
from unittest import mock

SPEC = importlib.util.spec_from_file_location(
    "caption_check", pathlib.Path(__file__).with_name("caption-capability-check.py"))
CHECK = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(CHECK)


def apk(folder, *names):
    path = pathlib.Path(folder) / "app.apk"
    with zipfile.ZipFile(path, "w") as out:
        for name in names:
            out.writestr(name, name)
    return path


class CaptionCapabilityCheckTest(unittest.TestCase):
    def test_everything_that_can_be_copied_is_also_removed(self):
        listed = CHECK.CLEAN_UP.removeprefix("rm -f -- ").split()
        names = CHECK.CODE_FILES + CHECK.LIB_FILES + CHECK.MODEL_FILES
        self.assertEqual(sorted(listed), sorted(f"{CHECK.REMOTE}/{name}" for name in names))
        self.assertEqual(CHECK.CLEAN_UP_FOLDER, f"rmdir -- {CHECK.REMOTE}")

    def test_only_code_engine_and_clip_are_taken_from_the_apk(self):
        with tempfile.TemporaryDirectory() as folder:
            out = pathlib.Path(folder) / "out"
            out.mkdir()
            path = apk(folder, "classes.dex", "classes2.dex", "resources.arsc", CHECK.CLIP,
                       "lib/arm64-v8a/libsherpa-onnx-jni.so", "lib/arm64-v8a/liblinphone.so")
            files = CHECK.split_apk(path, out)
            self.assertEqual([f.name for f in files], ["code.jar", "clip.wav", "libsherpa-onnx-jni.so"])
            self.assertEqual(zipfile.ZipFile(files[0]).namelist(), ["classes.dex", "classes2.dex"])

    def test_an_apk_without_the_check_is_refused(self):
        with tempfile.TemporaryDirectory() as folder, self.assertRaises(SystemExit):
            CHECK.split_apk(apk(folder, "classes.dex"), folder)

    def test_result_line_is_found_between_engine_output(self):
        self.assertEqual(CHECK.parse_result('noise\nCAPTION-CHECK {"load": 0.4}\n'), {"load": 0.4})
        self.assertIsNone(CHECK.parse_result("noise"))

    def test_heat_step(self):
        self.assertEqual(CHECK.parse_thermal("IsStatusOverride: false\nThermal Status: 1\n"), 1)
        self.assertIsNone(CHECK.parse_thermal(""))

    def test_guards_stop_a_hot_or_empty_phone(self):
        args = SimpleNamespace(max_minutes=1, start_c=32.0, stop_c=37.0, min_battery=30)
        phone = CHECK.Phone(args)
        for heat, level, start, stops in ((315, 80, True, False), (325, 80, True, True), (325, 80, False, False),
                                          (371, 80, False, True), (300, 29, False, True)):
            text = f"  level: {level}\n  scale: 100\n  temperature: {heat}\n"
            with self.subTest(heat=heat, level=level, start=start), mock.patch.object(phone, "shell", return_value=text):
                if stops:
                    self.assertRaises(CHECK.Stopped, phone.guard, start)
                else:
                    self.assertEqual(phone.guard(start), (heat / 10, level))


if __name__ == "__main__":
    unittest.main()
