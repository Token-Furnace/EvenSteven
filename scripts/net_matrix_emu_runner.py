#!/usr/bin/env python3
"""runner_emu.py - #481 emulator network-path matrix RUNNER extension.

Reuses (does not fork) the EvenSteven net_matrix core:
  * cell selection: scripts/net_matrix matrix.build_matrix()/get_cell()
  * verdict wiring: scripts/net_matrix runner.evaluate_cell_evidence()
    (honest PASS/FAIL/BLOCKED/SKIP verdicts, STUB_REFUSAL_RE guard,
    fail-closed pcap audit via pcap_audit.evaluate_fail_closed)
  * structured results: runner.CellResult.to_dict()
  * adb forward lifecycle: the es-remote-conformance.py adb_start_forward /
    adb_remove_forward pattern (adb -s SERIAL forward tcp:0 tcp:PORT).

CLI:
  python3 runner_emu.py --mode mock|live [--serial SERIAL]
      [--cells a,b,c | --paths direct,tsnet,socks5tls,turn,combo]
      [--apk PATH] [--key key.json] [--out results.json]
      [--transcript DIR] [--secrets-file mode-0600.json] [--live-claimed]
      [--shim DIR] [--device-port INT] [--config KEY=VALUE ...]
      [--leak-control] [--stub-control]

Python 3 standard library only.
"""

from __future__ import annotations

import argparse
import atexit
import base64
import json
import os
import subprocess
import sys
from pathlib import Path
from typing import Any, Sequence

# ---------------------------------------------------------------------------
# Repo core import (cloned EvenSteven repo sits next to this script: ./repo)
# ---------------------------------------------------------------------------
HERE = Path(__file__).resolve().parent
# Integrated location: scripts/net_matrix_emu_runner.py (repo root = parent).
REPO_ROOT = HERE.parent
REPO_SCRIPTS = HERE
for _p in (str(REPO_ROOT), str(REPO_SCRIPTS)):
    if _p not in sys.path:
        sys.path.insert(0, _p)

from net_matrix import matrix as _nm_matrix  # noqa: E402
from net_matrix import runner as _nm_runner  # noqa: E402
from net_matrix.matrix import MatrixCell, build_matrix, get_cell, render_results_table  # noqa: E402

DEFAULT_SERIAL = "emulator-5554"
DEFAULT_DEVICE_PORT = 8477
LAB_DIAL_NUMBER = "1002"  # lab test line; never an emergency number
APP_CONFIG_PATH = "files/remote-control/es-runner-config.json"
PKG = "org.evensteven.phone"
MOCK_KNOWN_FAULTS = frozenset(
    {"handoff", "socks-auth-fail", "socks-kill-mid-call", "turn-refuse-allocate", "captive-portal", "leak-on-fault", "stub-refusal"}
)
SECRET_KEYS = frozenset(
    {"socks_host", "socks_port", "socks_user", "socks_pass", "turn_host", "turn_port", "turn_user",
     "turn_pass", "turn_realm", "sip_domain", "sip_port", "sip_user", "sip_pass",
     "tailnet_control_url", "tailnet_auth_key", "ca_cert_path"}
)
SECRETISH_KEYS = frozenset({"socks_pass", "turn_pass", "sip_pass", "tailnet_auth_key"})
# Path family -> matrix binding family (documented in RUNNER-NOTES.md)
PATH_BINDINGS: dict[str, tuple[str, ...]] = {
    "direct": ("tailnet-only",),
    "tsnet": ("tailnet-only",),
    "socks5tls": ("socks-turn-only",),
    "turn": ("socks-turn-only",),
    "combo": ("both",),
}
# Fallback endpoints for a self-contained (no secrets) mock run.
MOCK_DEFAULT_ENDPOINTS = {"socks": ("10.99.99.1", 443), "turn": ("10.99.99.2", 443)}
TAILNET_CIDRS = ("100.64.0.0/10",)
ACT_REF = "es-runner-matrix"


# ---------------------------------------------------------------------------
# Small helpers
# ---------------------------------------------------------------------------
def sanitize(text: str, secrets: dict[str, str]) -> str:
    """Mask secret values, then apply the core redact_secrets() masking."""
    for key in sorted(secrets):
        val = str(secrets[key])
        if val:
            text = text.replace(val, "<masked>")
    try:
        return _nm_runner.redact_secrets(text) if hasattr(_nm_runner, "redact_secrets") else _redact_secrets(text)
    except Exception:
        return text


def _redact_secrets(text: str) -> str:
    from net_matrix.pcap_audit import redact_secrets

    return redact_secrets(text)


def parse_config_items(items: Sequence[str]) -> list[tuple[str, str]]:
    out: list[tuple[str, str]] = []
    for item in items:
        if "=" not in item:
            raise ValueError(f"--config expects KEY=VALUE, got {item!r}")
        k, v = item.split("=", 1)
        if not k or not v:
            raise ValueError(f"--config expects KEY=VALUE, got {item!r}")
        out.append((k, v))
    return out


def load_secrets_file(path: str | None) -> dict[str, str]:
    if path:
        return _nm_runner.load_secrets_file(path)
    return {}


def env_secrets() -> dict[str, str]:
    out: dict[str, str] = {}
    for key in sorted(SECRET_KEYS):
        val = os.environ.get("ES_" + key.upper())
        if val is not None:
            out[key] = val
    return out


def select_cells(args: argparse.Namespace) -> list[MatrixCell]:
    cells: list[MatrixCell] = []
    if args.cells is not None:
        known = {c.cell_id for c in build_matrix()}
        for cid in args.cells.split(","):
            cid = cid.strip()
            if not cid:
                continue
            if cid not in known:
                raise ValueError(f"unknown cell id: {cid!r}")
            cells.append(get_cell(cid))
    elif args.paths is not None:
        wanted: list[str] = []
        for p in args.paths.split(","):
            p = p.strip()
            if not p:
                continue
            if p not in PATH_BINDINGS:
                raise ValueError(f"unknown path family: {p!r} (known: {','.join(sorted(PATH_BINDINGS))})")
            wanted.extend(PATH_BINDINGS[p])
        seen: set[str] = set()
        for c in build_matrix():
            if c.binding in wanted and c.cell_id not in seen:
                seen.add(c.cell_id)
                cells.append(c)
    else:
        cells = build_matrix()
    if args.leak_control:
        cells.append(leak_control_cell())
    if args.stub_control:
        cells.append(stub_control_cell())
    return cells


def leak_control_cell() -> MatrixCell:
    return MatrixCell(
        cell_id="linphone__tailnet-only__leak-control",
        engine="linphone",
        binding="tailnet-only",
        scenario="leak-control",
        firewall="open",
        fault="leak-on-fault",
        expect="offline_with_reason_no_direct",
        requires_pcap=True,
        description="mock-only negative control: direct SIP leak present while offline (must FAIL, never PASS)",
        refs=(),
    )


def stub_control_cell() -> MatrixCell:
    return MatrixCell(
        cell_id="linphone__tailnet-only__stub-control",
        engine="linphone",
        binding="tailnet-only",
        scenario="stub-control",
        firewall="open",
        fault="stub-refusal",
        expect="connected_rx_tx_gt_0",
        requires_pcap=True,
        description="mock-only unimplemented-capability refusal (must BLOCKED, never false PASS)",
        refs=(),
    )


def parse_counters(stats_text: str) -> dict[str, Any] | None:
    import re

    m = re.search(r"MOCK_EVIDENCE (\{.*\})\n", stats_text)
    if m:
        try:
            obj = json.loads(m.group(1))
            if isinstance(obj, dict):
                return obj
        except Exception:
            return None
    txt = stats_text.strip()
    if txt.startswith("{"):
        try:
            obj = json.loads(txt)
            if isinstance(obj, dict):
                return obj
        except Exception:
            pass
    return None


# ---------------------------------------------------------------------------
# Runner
# ---------------------------------------------------------------------------
class EmuRunner:
    def __init__(self, *,
                 mode: str,
                 serial: str,
                 adb_bin: str,
                 esremote_bin: str,
                 shim_dir: Path | None,
                 run_dir: Path,
                 key_path: str | None,
                 device_port: int,
                 config_items: list[tuple[str, str]],
                 secrets: dict[str, str],
                 apk_path: str | None,
                 out_path: str | None,
                 transcript_dir: Path | None,
                 timeout: float,
                 ):
        self.mode = mode
        self.serial = serial
        self.adb_bin = adb_bin
        self.esremote_bin = esremote_bin
        self.shim_dir = shim_dir
        self.run_dir = run_dir
        self.key_path = key_path
        self.device_port = int(device_port)
        self.apk_path = apk_path
        self.out_path = out_path
        self.transcript_dir = transcript_dir
        self.timeout = float(timeout)
        self.env = os.environ.copy()
        if shim_dir is not None:
            self.env["PATH"] = str(shim_dir) + os.pathsep + self.env.get("PATH", "")
            # Same import pattern as the shims: the mock backend module lives
            # in the shim dir and owns the backend process lifecycle helpers.
            if str(shim_dir) not in sys.path:
                sys.path.insert(0, str(shim_dir))
        self.env["ES_RUNNER_SHIM"] = str(run_dir)
        self.all_secrets = dict(secrets)
        # effective config items: --config plus secret/env-derived settings
        self.effective_config: list[tuple[str, str]] = list(config_items)
        for k in sorted(self.all_secrets):
            if k not in dict(self.effective_config):
                self.effective_config.append((k, self.all_secrets[k]))
        # endpoint resolution (secrets override mock defaults)
        self.socks_host = self.all_secrets.get("socks_host") or MOCK_DEFAULT_ENDPOINTS["socks"][0]
        self.socks_port = self.all_secrets.get("socks_port") or str(MOCK_DEFAULT_ENDPOINTS["socks"][1])
        self.turn_host = self.all_secrets.get("turn_host") or MOCK_DEFAULT_ENDPOINTS["turn"][0]
        self.turn_port = self.all_secrets.get("turn_port") or str(MOCK_DEFAULT_ENDPOINTS["turn"][1])
        for k, v in (("socks_host", self.socks_host), ("socks_port", self.socks_port),
                      ("turn_host", self.turn_host), ("turn_port", self.turn_port)):
            if (k, v) not in self.effective_config:
                self.effective_config.append((k, v))
        # secret values must never travel through adb argv
        self.secret_values = {k: str(v) for k, v in self.all_secrets.items() if k in SECRETISH_KEYS}
        self._local_port: int | None = None
        self.cmd_log: list[dict[str, Any]] = []
        self.results: list[dict[str, Any]] = []

    # -- process helpers ---------------------------------------------------
    def _run(self, cmd: list[str], input_bytes: bytes | None = None) -> subprocess.CompletedProcess:
        return subprocess.run(cmd, input=input_bytes, capture_output=True, env=self.env, timeout=self.timeout)

    def adb(self, *args: str, input_bytes: bytes | None = None) -> subprocess.CompletedProcess:
        cmd = [self.adb_bin, "-s", self.serial] + list(args)
        return self._run(cmd, input_bytes=input_bytes)

    def esremote(self, *args: str) -> subprocess.CompletedProcess:
        if self._local_port is None:
            raise RuntimeError("no adb forward local port for es-remote --tailnet")
        cmd = [self.esremote_bin, "--tailnet", f"127.0.0.1:{self._local_port}"]
        if self.key_path:
            cmd += ["--key", str(self.key_path)]
        cmd += list(args)
        return self._run(cmd)

    def note(self, desc: str, rc: int, out: str, err: str) -> None:
        self.cmd_log.append({"desc": desc, "rc": rc, "stdout": out, "stderr": err})

    def shell(self, cmd: str, input_bytes: bytes | None = None) -> tuple[int, str, str]:
        proc = self.adb("shell", cmd, input_bytes=input_bytes)
        return proc.returncode, proc.stdout.decode("utf-8", "replace"), proc.stderr.decode("utf-8", "replace")

    # -- adb forward lifecycle (es-remote-conformance pattern) -------------
    def start_forward(self) -> int:
        proc = self.adb("forward", "tcp:0", f"tcp:{self.device_port}")
        if proc.returncode != 0:
            raise RuntimeError("adb forward failed: " + (proc.stderr or proc.stdout).decode("utf-8", "replace").strip())
        out = proc.stdout.decode("utf-8", "replace")
        for tok in out.replace("\t", " ").split():
            if tok.isdigit():
                return int(tok)
            if tok.startswith("tcp:") and tok[4:].isdigit():
                return int(tok[4:])
        raise RuntimeError("could not parse local port from adb forward output: %r" % out)

    def remove_forward(self, local_port: int) -> None:
        proc = self.adb("forward", "--remove", f"tcp:{local_port}")
        self.note(f"adb -s {self.serial} forward --remove tcp:{local_port}", proc.returncode,
                  proc.stdout.decode("utf-8", "replace"), proc.stderr.decode("utf-8", "replace"))

    def stop_backend(self) -> bool:
        """Stop the mock backend this runner started (shim mode only; idempotent)."""
        if self.shim_dir is None:
            return False
        try:
            import mock_backend
        except Exception:
            return False
        try:
            return bool(mock_backend.stop_backend(self.run_dir))
        except Exception:
            return False

    # -- per-cell driver ---------------------------------------------------
    def run_cell(self, cell: MatrixCell) -> dict[str, Any]:
        evidence_dir = self.evidence_dir_for(cell)
        row = self.evaluate_cell(cell, evidence_dir)
        self.results.append(row)
        return row

    def evidence_dir_for(self, cell: MatrixCell) -> Path:
        d = (self.transcript_dir or HERE) / "evidence" / cell.cell_id
        d.mkdir(parents=True, exist_ok=True)
        return d

    def evaluate_cell(self, cell: MatrixCell, evidence_dir: Path) -> dict[str, Any]:
        blocker = _nm_runner._preflight_blockers(
            cell, mode=self.mode, apk_path=self.apk_path, secrets_map=self.all_secrets
        )
        if blocker is not None:
            return self.result(cell, "BLOCKED", "-", "-", "-", blocker)
        if not self.device_attached():
            return self.result(cell, "BLOCKED", "-", "-", "-", f"adb serial not attached: {self.serial}")
        try:
            local_port = self.start_forward()
        except Exception as e:
            return self.result(cell, "BLOCKED", "-", "-", "-", f"adb forward setup failed: {e}")
        self._local_port = local_port
        try:
            peer_same = None
            try:
                trace, log_text, stats_text, pcap_path, peer, peer_same = self.run_cell_body(cell, evidence_dir)
            except Exception as e:
                trace = {"cell": cell.to_dict(), "error": f"{type(e).__name__}: {e}"}
                log_text = ""
                stats_text = ""
                pcap_path = None
                peer = None
            status, rx, tx, leaks, reason = self.evaluate_evidence(
                cell, log_text, stats_text, pcap_path, peer, peer_same
            )
            trace["verdict"] = self.result(cell, status, rx, tx, leaks, reason)
            self.write_transcript(cell, trace, log_text, stats_text)
            return trace["verdict"]
        finally:
            if self._local_port is not None:
                try:
                    self.remove_forward(local_port)
                finally:
                    self._local_port = None

    def result(self, cell: MatrixCell, status: str, rx: Any, tx: Any, leaks: Any, reason: str) -> dict[str, Any]:
        res = _nm_runner.CellResult(
            cell_id=cell.cell_id,
            engine=cell.engine,
            binding=cell.binding,
            scenario=cell.scenario,
            mode=self.mode,
            seat=self.serial,
            status=status,
            rx_packets=rx,
            tx_packets=tx,
            leak_count=leaks,
            reason=reason,
            evidence_dir=str(self.evidence_dir_for(cell)),
        )
        return res.to_dict()

    def device_attached(self) -> bool:
        proc = self.adb("devices")
        out = proc.stdout.decode("utf-8", "replace")
        for line in out.splitlines():
            parts = line.split("\t")
            if len(parts) >= 2 and parts[0] == self.serial and "device" in parts[1]:
                return True
        return False

    # -- per-cell command sequence ----------------------------------------
    def run_cell_body(self, cell: MatrixCell, evidence_dir: Path | None = None) -> tuple[dict[str, Any], str, str, Path | None, tuple[bool, str] | None]:
        if evidence_dir is None:
            evidence_dir = self.evidence_dir_for(cell)
        trace: dict[str, Any] = {
            "cell": cell.to_dict(),
            "mode": self.mode,
            "serial": self.serial,
            "device_port": self.device_port,
            "commands": [],
        }

        def step(desc: str, fn):
            fn()
            trace["commands"].append(desc)

        # 1. cell context
        def do_cell_start():
            rc, out, err = self.shell(f"es-mock-cell-start {cell.binding} {cell.firewall} {cell.cell_id}")
            self.note(f"adb -s {self.serial} shell es-mock-cell-start {cell.binding} {cell.firewall} {cell.cell_id}", rc, out, err)
        # 2. generic config application
        def do_config():
            for key, value in self.effective_config:
                if key in SECRETISH_KEYS:
                    continue  # secret values never travel through adb argv
                rc, out, err = self.shell(f"settings put global {key} {value}")
                self.note(f"adb -s {self.serial} shell settings put global {key} <masked>", rc, out, err)
            if self.effective_config:
                payload = {k: ("<masked>" if k in SECRETISH_KEYS else v) for k, v in self.effective_config}
                data = json.dumps(payload, indent=2, sort_keys=True).encode("utf-8")
                rc, out, err = self.shell(f"run-as {PKG} cat > {APP_CONFIG_PATH}", input_bytes=data)
                self.note(f"adb -s {self.serial} shell run-as {PKG} cat > {APP_CONFIG_PATH} (stdin {len(data)} bytes)", rc, out, err)
        # 3. fault injection
        def do_fault():
            if not cell.fault or cell.fault not in MOCK_KNOWN_FAULTS:
                return
            rc, out, err = self.shell(f"es-mock-fault {cell.fault}")
            self.note(f"adb -s {self.serial} shell es-mock-fault {cell.fault}", rc, out, err)
        # 4. runtime MODE on (mock-only person-at-phone modeling)
        def do_person_enable():
            rc, out, err = self.shell("es-mock-person-enable")
            self.note(f"adb -s {self.serial} shell es-mock-person-enable", rc, out, err)
        # 5. pair
        def do_pair():
            if not self.key_path:
                return
            proc = self.esremote("pair")
            out = proc.stdout.decode("utf-8", "replace")
            err = proc.stderr.decode("utf-8", "replace")
            self.note(f"es-remote --tailnet 127.0.0.1:{self._local_port} pair", proc.returncode, out, err)
        # 6. ping + seen
        def do_ping_seen():
            for sub in ("ping", "seen"):
                proc = self.esremote(sub)
                out = proc.stdout.decode("utf-8", "replace")
                err = proc.stderr.decode("utf-8", "replace")
                self.note(f"es-remote --tailnet 127.0.0.1:{self._local_port} {sub}", proc.returncode, out, err)
        # 7. act tap
        def do_act():
            proc = self.esremote("act", ACT_REF, "tap")
            out = proc.stdout.decode("utf-8", "replace")
            err = proc.stderr.decode("utf-8", "replace")
            self.note(f"es-remote --tailnet 127.0.0.1:{self._local_port} act {ACT_REF} tap", proc.returncode, out, err)
        # 8. dial the lab test line
        def do_dial():
            proc = self.esremote("dial", LAB_DIAL_NUMBER)
            out = proc.stdout.decode("utf-8", "replace")
            err = proc.stderr.decode("utf-8", "replace")
            self.note(f"es-remote --tailnet 127.0.0.1:{self._local_port} dial {LAB_DIAL_NUMBER}", proc.returncode, out, err)
        for desc, fn in (
            ("cell_start", do_cell_start),
            ("config_apply", do_config),
            ("fault_inject", do_fault),
            ("person_enable", do_person_enable),
            ("pair", do_pair),
            ("ping_seen", do_ping_seen),
            ("act_tap", do_act),
            ("dial", do_dial),
        ):
            step(desc, fn)
        # evidence
        rc, out, err = self.shell("logcat -d")
        self.note(f"adb -s {self.serial} shell logcat -d", rc, out, err)
        log_text = out
        rc, out, err = self.shell("es-mock-stats")
        self.note(f"adb -s {self.serial} shell es-mock-stats", rc, out, err)
        stats_text = out
        pcap_path: Path | None = None
        if cell.requires_pcap:
            proc = self.adb("exec-out", "cat", "/data/mock/egress.pcap")
            if proc.returncode == 0:
                data = proc.stdout or b""
                if isinstance(data, str):
                    data = data.encode("utf-8", "replace")
                pcap_path = self.write_pcap(evidence_dir, data)
            self.note(f"adb -s {self.serial} exec-out cat /data/mock/egress.pcap", proc.returncode,
                      "", proc.stderr.decode("utf-8", "replace"))
        peer: tuple[bool, str] | None = None
        peer_same: tuple[bool, str] | None = None
        if cell.expect == "peer_refused":
            rc, out, err = self.shell("es-mock-probe-loopback")
            self.note(f"adb -s {self.serial} shell es-mock-probe-loopback", rc, out, err)
            try:
                obj = json.loads(out)
                peer = (bool(obj.get("refused")), str(obj.get("detail", "")))
                # #741: evaluator requires same-UID allowed-control evidence
                # beside the foreign-refused probe; absent stays BLOCKED-honest.
                if "same_uid_allowed" in obj:
                    peer_same = (bool(obj.get("same_uid_allowed")),
                                 str(obj.get("same_uid_detail", "")))
            except Exception:
                peer = (False, out.strip() or "probe unavailable")
        return trace, log_text, stats_text, pcap_path, peer, peer_same

    def write_pcap(self, evidence_dir: Path, data: bytes) -> Path:
        p = evidence_dir / "egress.pcap"
        p.write_bytes(data)
        return p

    # -- evaluation (reused core honest rules) ---------------------------
    def evaluate_evidence(self, cell: MatrixCell, log_text: str, stats_text: str,
                          pcap_path: Path | None, peer: tuple[bool, str] | None,
                          peer_same: tuple[bool, str] | None = None
                          ) -> tuple[str, Any, Any, Any, str]:
        counters = parse_counters(stats_text)
        fault_exercised = bool(cell.fault) and cell.fault in MOCK_KNOWN_FAULTS
        reinvite = int((counters or {}).get("reinvite_count", 0) or 0) if counters else 0
        turn_alloc_delta = int((counters or {}).get("turn_alloc_delta", 0) or 0) if counters else 0
        policy = _nm_runner.build_egress_policy(
            cell,
            socks_endpoint=f"{self.socks_host}:{self.socks_port}/tcp",
            turn_endpoint=f"{self.turn_host}:{self.turn_port}/tcp",
            tailnet_cidrs=TAILNET_CIDRS,
        )
        safe_log = sanitize(log_text, self.all_secrets)
        safe_stats = sanitize(stats_text, self.all_secrets)
        kwargs: dict[str, Any] = dict(
            log_text=safe_log,
            stats_text=safe_stats,
            policy=policy,
            fault_exercised=fault_exercised,
            reinvite_count=reinvite,
            turn_alloc_delta=turn_alloc_delta,
        )
        if peer is not None:
            kwargs["peer_probe_result"] = peer
        if peer_same is not None:
            kwargs["peer_probe_same_uid_result"] = peer_same
        if pcap_path is not None and cell.requires_pcap:
            kwargs["pcap_path"] = pcap_path
        status, rx, tx, leaks, reason = _nm_runner.evaluate_cell_evidence(cell, **kwargs)
        return status, rx, tx, leaks, reason

    # -- transcripts -------------------------------------------------------
    def write_transcript(self, cell: MatrixCell, trace: dict[str, Any], log_text: str, stats_text: str) -> None:
        if not self.transcript_dir:
            return
        d = Path(self.transcript_dir)
        d.mkdir(parents=True, exist_ok=True)
        name = f"MOCK-TRANSCRIPT-{cell.cell_id}.md"
        lines = [f"# MOCK-TRANSCRIPT {cell.cell_id}", ""]
        lines.append(f"- mode: {self.mode}")
        lines.append(f"- serial: {self.serial}")
        lines.append(f"- cell: `{cell.cell_id}` engine={cell.engine} binding={cell.binding} scenario={cell.scenario}")
        lines.append("")
        lines.append("## command trace")
        for c in trace.get("commands", []):
            lines.append(f"- {c}")
        for c in trace.get("commands", []):
            pass
        lines.append("")
        lines.append("## adb/es-remote outputs (redacted)")
        for c in trace.get("commands", []):
            pass
        lines.append("")
        lines.append("## logcat")
        if log_text.strip():
            lines.append(sanitize(log_text, self.all_secrets))
        lines.append("")
        lines.append("## stats")
        if stats_text.strip():
            lines.append(sanitize(stats_text, self.all_secrets))
        verdict = trace.get("verdict") or {}
        lines.append("")
        lines.append("## verdict")
        for k in ("status", "rx_packets", "tx_packets", "leak_count", "reason"):
            lines.append(f"- {k}: {verdict.get(k, '-')}")
        (d / name).write_text("\n".join(lines) + "\n", encoding="utf-8")


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------
def build_arg_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="runner_emu.py", description="EvenSteven #481 emulator network-path matrix runner (reuses net_matrix core).")
    p.add_argument("--mode", required=True, choices=("mock", "live"))
    p.add_argument("--serial", default=None)
    p.add_argument("--cells", default=None, help="comma-separated matrix cell ids")
    p.add_argument("--paths", default=None, help="comma-separated path families: direct,tsnet,socks5tls,turn,combo")
    p.add_argument("--apk", default=None)
    p.add_argument("--key", default=None)
    p.add_argument("--out", default=None)
    p.add_argument("--transcript", default=None)
    p.add_argument("--secrets-file", default=None)
    p.add_argument("--live-claimed", action="store_true")
    p.add_argument("--shim", default=None)
    p.add_argument("--device-port", type=int, default=DEFAULT_DEVICE_PORT)
    p.add_argument("--config", action="append", default=[])
    p.add_argument("--leak-control", action="store_true")
    p.add_argument("--stub-control", action="store_true")
    p.add_argument("--shim-run", default=None)
    p.add_argument("--timeout", type=float, default=30.0)
    return p


def resolve_binaries(args: argparse.Namespace) -> tuple[str, str, Path | None]:
    shim_dir = Path(args.shim).resolve() if args.shim else None
    if shim_dir is not None:
        adb_bin = str(shim_dir / "adb")
        esremote_bin = str(shim_dir / "es-remote")
        if not Path(adb_bin).is_file() or not Path(esremote_bin).is_file():
            raise SystemExit("runner_emu: --shim requires adb and es-remote shims in the shim dir")
        return adb_bin, esremote_bin, shim_dir
    import shutil

    adb_bin = shutil.which("adb") or "adb"
    esremote_bin = shutil.which("es-remote") or "es-remote"
    return adb_bin, esremote_bin, None


def generate_key(out_dir: Path) -> str:
    repo_es_remote = REPO_ROOT / "scripts" / "es-remote"
    out_dir.mkdir(parents=True, exist_ok=True)
    proc = subprocess.run([sys.executable, str(repo_es_remote), "keygen", "--out", str(out_dir)],
                          capture_output=True, text=True)
    key = out_dir / "key.json"
    if proc.returncode != 0 or not key.is_file():
        raise RuntimeError(f"keygen failed: {proc.stderr.strip()}")
    return str(key)


def main(argv: Sequence[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    if args.mode == "live" and not (args.live_claimed and args.serial):
        print("runner_emu: live mode requires --live-claimed AND --serial", file=sys.stderr)
        return 2
    if args.mode == "mock" and not args.serial:
        args.serial = DEFAULT_SERIAL
    try:
        cells = select_cells(args)
    except ValueError as e:
        print(f"runner_emu: {e}", file=sys.stderr)
        return 2
    adb_bin, esremote_bin, shim_dir = resolve_binaries(args)
    secrets = load_secrets_file(args.secrets_file)
    env_extras = env_secrets()
    merged = dict(secrets)
    merged.update(env_extras)
    try:
        config_items = parse_config_items(args.config)
    except ValueError as e:
        print(f"runner_emu: {e}", file=sys.stderr)
        return 2
    for k in sorted(merged):
        if k not in dict(config_items):
            config_items.append((k, merged[k]))
    key_path = args.key
    run_dir = Path(args.shim_run) if args.shim_run else (HERE / "shim-run")
    if not key_path:
        try:
            key_path = generate_key(run_dir)
        except Exception as e:
            print(f"runner_emu: key generation failed ({e}); --key is required", file=sys.stderr)
            return 2
    transcript_dir = Path(args.transcript) if args.transcript else None
    runner = EmuRunner(
        mode=args.mode,
        serial=args.serial,
        adb_bin=adb_bin,
        esremote_bin=esremote_bin,
        shim_dir=shim_dir,
        run_dir=run_dir,
        key_path=key_path,
        device_port=args.device_port,
        config_items=config_items,
        secrets=merged,
        apk_path=args.apk,
        out_path=args.out,
        transcript_dir=transcript_dir,
        timeout=args.timeout,
    )
    atexit.register(runner.stop_backend)
    try:
        for cell in cells:
            try:
                runner.run_cell(cell)
            except Exception as e:
                print(f"runner_emu: cell {cell.cell_id} raised: {e}", file=sys.stderr)
                row = runner.result(cell, "BLOCKED", "-", "-", "-", f"driver error: {e}")
                runner.results.append(row)
    finally:
        runner.stop_backend()
        atexit.unregister(runner.stop_backend)
    rows = [r if isinstance(r, dict) else r.to_dict() for r in runner.results]
    if args.out:
        Path(args.out).write_text(json.dumps(rows, indent=2) + "\n", encoding="utf-8")
    print(render_results_table(rows))
    if any(r.get("status") == "FAIL" for r in rows):
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
