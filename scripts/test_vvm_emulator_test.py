"""Exercise fixture construction without a device, modem or mailbox."""
import os
import unittest
from unittest.mock import patch

import vvm_emulator_test as rig


class VoicemailFixtureTest(unittest.TestCase):
    def test_missing_configuration_stops_before_adb(self):
        with patch.dict(os.environ, {}, clear=True), patch.object(rig, "Emulator") as emulator:
            with self.assertRaisesRegex(ValueError, "VVM_TEST_HOST"):
                rig.test_cases()
            emulator.assert_not_called()

    def test_single_and_split_controls(self):
        values = dict(VVM_TEST_HOST="example.invalid", VVM_TEST_USER="sample", VVM_TEST_PASSWORD="dummy")
        with patch.dict(os.environ, values):
            cases = rig.test_cases()
            self.assertEqual(10, len(cases))
            self.assertEqual(1, len(cases[1][1]))
            self.assertIn(b"srv=example.invalid;ipt=9;u=sample;pw=dummy", bytes.fromhex(cases[1][1][0]))
            parts = cases[8][1]
            self.assertGreater(len(parts), 1)
            self.assertNotIn(b"pw=", bytes.fromhex(parts[0]))
            for value in ("", "a;b", "a\nb", "x" * 160):
                with self.subTest(length=len(value)), patch.dict(os.environ, VVM_TEST_PASSWORD=value):
                    with self.assertRaises(ValueError):
                        rig.test_cases()
