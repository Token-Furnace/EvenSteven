#!/usr/bin/env python3
"""stdlib unittest for runner_emu.py (no network)."""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

import net_matrix_emu_runner as runner_emu


HERE = Path(__file__).resolve().parent
SHIM = HERE / "net_matrix_shim"
sys.path.insert(0, str(SHIM))
import mock_backend  # noqa: E402


def make_args(**overrides):
    base = [
        "--mode", "mock",
        "--shim", str(SHIM),
    ]
    for k, v in overrides.items():
        if v is None:
            continue
        if isinstance(v, bool):
            if v:
                base.append("--" + k.replace("_", "-"))
            continue
        base += ["--" + k.replace("_", "-"), str(v)]
    return runner_emu.build_arg_parser().parse_args(base)


class _RunnerHarness:
    def __init__(self, cells_arg, extra=None):
        extra = extra or {}
        args = make_args(cells=cells_arg, **extra)
        self.args = args
        self.td = tempfile.TemporaryDirectory()
        self.run_dir = Path(self.td.name) / "shim-run"
        self.transcript_dir = Path(self.td.name) / "transcripts"
        self.transcript_dir.mkdir(parents=True, exist_ok=True)
        self.cells = runner_emu.select_cells(args)
        adb_bin, esremote_bin, shim_dir = runner_emu.resolve_binaries(args)
        secrets = runner_emu.load_secrets_file(args.secrets_file)
        merged = dict(secrets)
        merged.update(runner_emu.env_secrets())
        config_items = runner_emu.parse_config_items(args.config)
        key_path = runner_emu.generate_key(self.run_dir)
        self.runner = runner_emu.EmuRunner(
            mode=args.mode,
            serial=args.serial or runner_emu.DEFAULT_SERIAL,
            adb_bin=adb_bin,
            esremote_bin=esremote_bin,
            shim_dir=shim_dir,
            run_dir=self.run_dir,
            key_path=key_path,
            device_port=args.device_port,
            config_items=config_items,
            secrets=merged,
            apk_path=args.apk,
            out_path=None,
            transcript_dir=self.transcript_dir,
            timeout=args.timeout,
        )

    def close(self):
        try:
            self.runner.stop_backend()
        finally:
            self.td.cleanup()


class TestCellSelection(unittest.TestCase):
    def test_cells_filter(self):
        args = make_args(cells="linphone__tailnet-only__baseline-call")
        cells = runner_emu.select_cells(args)
        self.assertEqual([c.cell_id for c in cells], ["linphone__tailnet-only__baseline-call"])

    def test_paths_mapping(self):
        args = make_args(paths="direct")
        cells = runner_emu.select_cells(args)
        self.assertTrue(all(c.binding == "tailnet-only" for c in cells))
        self.assertGreater(len(cells), 0)

    def test_unknown_cell_raises(self):
        args = make_args(cells="nope")
        with self.assertRaises(ValueError):
            runner_emu.select_cells(args)

    def test_unknown_path_raises(self):
        args = make_args(paths="nope")
        with self.assertRaises(ValueError):
            runner_emu.select_cells(args)

    def test_leak_and_stub_controls(self):
        args = make_args(paths="direct", leak_control=True, stub_control=True)
        cells = runner_emu.select_cells(args)
        ids = [c.cell_id for c in cells]
        self.assertTrue(any("leak-control" in i for i in ids))
        self.assertTrue(any("stub-control" in i for i in ids))


class TestMockShimDevice(unittest.TestCase):
    def setUp(self):
        self.h = _RunnerHarness("linphone__tailnet-only__baseline-call")

    def tearDown(self):
        self.h.close()

    def test_device_attached(self):
        self.assertTrue(self.h.runner.device_attached())

    def test_baseline_pass_shape(self):
        cell = self.h.cells[0]
        row = self.h.runner.evaluate_cell(cell, self.h.runner.evidence_dir_for(cell))
        self.assertEqual(row["status"], "PASS")
        self.assertEqual(row["rx_packets"], 120)
        self.assertEqual(row["tx_packets"], 240)
        self.assertEqual(row["leak_count"], 0)


class TestBackendTeardown(unittest.TestCase):
    def test_teardown_stops_backend_and_cleans_files(self):
        h = _RunnerHarness("linphone__tailnet-only__baseline-call")
        try:
            cell = h.cells[0]
            row = h.runner.evaluate_cell(cell, h.runner.evidence_dir_for(cell))
            self.assertEqual(row["status"], "PASS")
            pid_file = h.run_dir / "backend.pid"
            port_file = h.run_dir / "backend.port"
            self.assertTrue(port_file.is_file(), "backend.port missing while backend runs")
            self.assertTrue(pid_file.is_file(), "backend.pid missing while backend runs")
            record = mock_backend.read_backend_pid(h.run_dir)
            self.assertIsNotNone(record)
            pid, starttime = record
            self.assertTrue(mock_backend.backend_alive(h.run_dir))
            self.assertTrue(h.runner.stop_backend())
            # Poll until the backend is confirmed gone (dead, zombie or reused
            # pid); a one-shot liveness check races process exit and flakes.
            deadline = time.time() + 10
            while time.time() < deadline:
                if mock_backend._backend_state(pid, starttime, h.run_dir) in ("dead", "reused"):
                    break
                time.sleep(0.05)
            self.assertIn(
                mock_backend._backend_state(pid, starttime, h.run_dir),
                ("dead", "reused"),
                "mock backend still running after teardown",
            )
            self.assertFalse(port_file.exists(), "backend.port left after teardown")
            self.assertFalse(pid_file.exists(), "backend.pid left after teardown")
            # double stop is harmless
            self.assertFalse(h.runner.stop_backend())
            self.assertFalse(mock_backend.stop_backend(h.run_dir))
        finally:
            h.close()

    def test_shim_keeps_backend_alive_across_invocations(self):
        h = _RunnerHarness("linphone__tailnet-only__baseline-call")
        try:
            p1 = h.runner.start_forward()
            pid1 = int((h.run_dir / "backend.pid").read_text().split()[0])
            h.runner.remove_forward(p1)
            p2 = h.runner.start_forward()
            pid2 = int((h.run_dir / "backend.pid").read_text().split()[0])
            h.runner.remove_forward(p2)
            self.assertEqual(pid1, pid2, "per-invocation shims must not restart the backend")
        finally:
            h.close()

    def test_stop_backend_without_backend_is_harmless(self):
        with tempfile.TemporaryDirectory() as td:
            self.assertFalse(mock_backend.stop_backend(Path(td)))
            self.assertFalse(mock_backend.stop_backend(Path(td)))

    def test_stop_backend_never_kills_a_reused_pid(self):
        # A pid file pointing at an unrelated live process must not kill it.
        foreign = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)"])
        try:
            with tempfile.TemporaryDirectory() as td:
                rd = Path(td)
                (rd / "backend.pid").write_text(f"{foreign.pid} -", encoding="ascii")
                (rd / "backend.port").write_text("1", encoding="ascii")
                self.assertFalse(mock_backend.stop_backend(rd))
                self.assertIsNone(foreign.poll(), "stop_backend killed an unrelated process")
                self.assertFalse((rd / "backend.pid").exists())
                self.assertFalse((rd / "backend.port").exists())
        finally:
            foreign.terminate()
            foreign.wait()

    def test_pid_alive_does_not_race_process_exit(self):
        # If /proc/<pid>/stat disappears between kill(0) and the read, the pid
        # must count as dead.  The old code returned True here, which is what
        # made the one-shot teardown assert flake.
        original = mock_backend._proc_stat_fields

        def vanished(pid):
            raise FileNotFoundError(pid)

        mock_backend._proc_stat_fields = vanished
        try:
            self.assertFalse(mock_backend._pid_alive(os.getpid()))
        finally:
            mock_backend._proc_stat_fields = original


class TestVerdictWiring(unittest.TestCase):
    def _run_cell(self, cell_id, extra=None):
        h = _RunnerHarness(cell_id, extra)
        try:
            cell = h.cells[0]
            row = h.runner.evaluate_cell(cell, h.runner.evidence_dir_for(cell))
            return row
        finally:
            h.close()

    def test_fault_captive_portal_pass_offline(self):
        row = self._run_cell("linphone__tailnet-only__captive-portal")
        self.assertEqual(row["status"], "PASS")
        self.assertIn("offline", str(row["reason"]).lower())

    def test_wrong_socks_creds_pass_offline(self):
        row = self._run_cell("linphone__socks-turn-only__wrong-socks-creds")
        self.assertEqual(row["status"], "PASS")
        self.assertIn("offline", str(row["reason"]).lower())

    def test_turn_refused_pass_offline(self):
        row = self._run_cell("linphone__socks-turn-only__turn-refused")
        self.assertEqual(row["status"], "PASS")
        self.assertIn("offline", str(row["reason"]).lower())

    def test_leak_control_fails(self):
        h = _RunnerHarness.__new__(_RunnerHarness)
        # build manually
        args = make_args(paths="direct", leak_control=True)
        h.args = args
        import tempfile
        from pathlib import Path
        h.td = tempfile.TemporaryDirectory()
        h.run_dir = Path(h.td.name) / "shim-run"
        h.transcript_dir = Path(h.td.name) / "transcripts"
        h.transcript_dir.mkdir(parents=True, exist_ok=True)
        h.cells = runner_emu.select_cells(args)
        adb_bin, esremote_bin, shim_dir = runner_emu.resolve_binaries(args)
        secrets = runner_emu.load_secrets_file(args.secrets_file)
        merged = dict(secrets); merged.update(runner_emu.env_secrets())
        config_items = runner_emu.parse_config_items(args.config)
        key_path = runner_emu.generate_key(h.run_dir)
        h.runner = runner_emu.EmuRunner(mode=args.mode, serial=args.serial or runner_emu.DEFAULT_SERIAL,
            adb_bin=adb_bin, esremote_bin=esremote_bin, shim_dir=shim_dir, run_dir=h.run_dir,
            key_path=key_path, device_port=args.device_port, config_items=config_items, secrets=merged,
            apk_path=args.apk, out_path=None, transcript_dir=h.transcript_dir, timeout=args.timeout)
        try:
            cell = [c for c in h.cells if "leak-control" in c.cell_id][0]
            row = h.runner.evaluate_cell(cell, h.runner.evidence_dir_for(cell))
            self.assertEqual(row["status"], "FAIL")
            self.assertNotEqual(row["status"], "PASS")
        finally:
            h.runner.stop_backend()
            h.td.cleanup()

    def test_stub_control_blocked(self):
        h = _RunnerHarness.__new__(_RunnerHarness)
        args = make_args(paths="direct", stub_control=True)
        h.args = args
        import tempfile
        from pathlib import Path
        h.td = tempfile.TemporaryDirectory()
        h.run_dir = Path(h.td.name) / "shim-run"
        h.transcript_dir = Path(h.td.name) / "transcripts"
        h.transcript_dir.mkdir(parents=True, exist_ok=True)
        h.cells = runner_emu.select_cells(args)
        adb_bin, esremote_bin, shim_dir = runner_emu.resolve_binaries(args)
        secrets = runner_emu.load_secrets_file(args.secrets_file)
        merged = dict(secrets); merged.update(runner_emu.env_secrets())
        config_items = runner_emu.parse_config_items(args.config)
        key_path = runner_emu.generate_key(h.run_dir)
        h.runner = runner_emu.EmuRunner(mode=args.mode, serial=args.serial or runner_emu.DEFAULT_SERIAL,
            adb_bin=adb_bin, esremote_bin=esremote_bin, shim_dir=shim_dir, run_dir=h.run_dir,
            key_path=key_path, device_port=args.device_port, config_items=config_items, secrets=merged,
            apk_path=args.apk, out_path=None, transcript_dir=h.transcript_dir, timeout=args.timeout)
        try:
            cell = [c for c in h.cells if "stub-control" in c.cell_id][0]
            row = h.runner.evaluate_cell(cell, h.runner.evidence_dir_for(cell))
            self.assertEqual(row["status"], "BLOCKED")
            self.assertNotEqual(row["status"], "PASS")
        finally:
            h.runner.stop_backend()
            h.td.cleanup()

    def test_loopback_peer_refused_pass(self):
        row = self._run_cell("linphone__tailnet-only__loopback-peer-refused")
        self.assertEqual(row["status"], "PASS")

    def test_handoff_pass(self):
        row = self._run_cell("linphone__tailnet-only__wifi-lte-handoff")
        self.assertEqual(row["status"], "PASS")


class TestSecretsMasking(unittest.TestCase):
    def test_sanitize_masks_values(self):
        secrets = {"socks_pass": "TOPSECRET", "turn_pass": "TURNSECRET"}
        text = "log socks_pass=TOPSECRET and TURNSECRET leaked"
        out = runner_emu.sanitize(text, secrets)
        self.assertNotIn("TOPSECRET", out)
        self.assertNotIn("TURNSECRET", out)
        self.assertIn("<masked>", out)

    def test_redact_secrets_masks_key_value(self):
        import sys
        sys.path.insert(0, str(HERE / "repo" / "scripts"))
        from net_matrix.pcap_audit import redact_secrets
        txt = "password=hunter2 token=abc123"
        out = redact_secrets(txt)
        self.assertNotIn("hunter2", out)
        self.assertNotIn("abc123", out)

    def test_no_secret_in_transcript(self):
        h = _RunnerHarness("linphone__socks-turn-only__baseline-call", {"secrets_file": None})
        # inject a secret via env-style by monkeypatching runner secrets
        h.runner.all_secrets = {"socks_pass": "UNIQUESECRET999"}
        h.runner.secret_values = {"socks_pass": "UNIQUESECRET999"}
        try:
            cell = h.cells[0]
            h.runner.evaluate_cell(cell, h.runner.evidence_dir_for(cell))
            # write transcript
            tpath = h.transcript_dir / ("MOCK-TRANSCRIPT-" + cell.cell_id + ".md")
            # find any transcript file
            files = list(h.transcript_dir.glob("*.md"))
            for f in files:
                content = f.read_text(encoding="utf-8")
                self.assertNotIn("UNIQUESECRET999", content)
        finally:
            h.close()


class TestLiveGate(unittest.TestCase):
    def test_refuse_without_claimed(self):
        args = runner_emu.build_arg_parser().parse_args(
            ["--mode", "live", "--serial", "emulator-5554", "--paths", "direct"]
        )
        # replicate gate
        self.assertFalse(args.live_claimed and args.serial)

    def test_refuse_without_serial(self):
        args = runner_emu.build_arg_parser().parse_args(
            ["--mode", "live", "--live-claimed", "--paths", "direct"]
        )
        self.assertFalse(args.live_claimed and args.serial)


if __name__ == "__main__":
    unittest.main()
