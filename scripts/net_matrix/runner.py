"""Single-command runner for the EvenSteven emulator network-path matrix (issue #481).

Supports:
  python3 -m scripts.net_matrix.runner run <cell-id> --mode synthetic|live --seat <SEAT> [--serial <SERIAL>]
  python3 -m scripts.net_matrix.runner batch --mode synthetic --seat <SEAT> [--engine ...] [--binding ...]

Enforces honest verdicts:
- Missing native engine payload (e.g. ``libbaresip.so`` not bundled) -> ``BLOCKED``
- Missing live endpoint config (e.g. SOCKS5/TURN server not yet provisioned) -> ``BLOCKED``
- Unimplemented capability refusal on a positive OR fault cell (so a stub gate
  never yields a false ``PASS`` on a negative test!) -> ``BLOCKED``
- Secrets are loaded from a mode-0600 JSON file or env vars in memory only and
  are never logged, echoed, or written to evidence.
"""

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
from typing import Any, Mapping, Sequence
import zipfile

from . import emu_net
from .matrix import BINDINGS, ENGINES, MatrixCell, build_matrix, get_cell, render_results_table
from .pcap_audit import (
    EgressPolicy,
    EndpointRule,
    audit_pcap,
    evaluate_fail_closed,
    parse_media_counters,
    redact_secrets,
)

PKG = "org.evensteven.phone"
STUB_REFUSAL_RE = re.compile(
    r"(?i)(signaling proxy unavailable|relay-only media unavailable|"
    r"account signaling proxy refused|account media relay refused|"
    r"cannot restrict media to relay|baresip build cannot restrict media|"
    r"embedded relay required but unavailable|unavailable in this engine)"
)


@dataclass
class CellResult:
    cell_id: str
    engine: str
    binding: str
    scenario: str
    mode: str
    seat: str
    status: str  # PASS | FAIL | BLOCKED | SKIP
    rx_packets: int | str = "-"
    tx_packets: int | str = "-"
    leak_count: int | str = "-"
    reason: str = ""
    evidence_dir: str = ""

    def to_dict(self) -> dict[str, object]:
        return asdict(self)


def load_secrets_file(path: str | Path | None) -> dict[str, str]:
    """Load credentials JSON in memory without printing values.

    Expected optional field names (never committed):
      socks_host, socks_port, socks_user, socks_pass,
      turn_host, turn_port, turn_user, turn_pass, turn_realm,
      sip_domain, sip_port, sip_user, sip_pass,
      tailnet_control_url, tailnet_auth_key, ca_cert_path
    """
    if not path:
        return {}
    p = Path(path)
    if not p.is_file():
        raise FileNotFoundError(f"secrets file not found: {p}")
    raw = json.loads(p.read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        raise ValueError("secrets file must contain a JSON object")
    return {str(k): str(v) for k, v in raw.items() if v is not None}


def apk_has_native_lib(apk_path: str | Path | None, lib_name: str) -> bool:
    if not apk_path:
        return False
    p = Path(apk_path)
    if not p.is_file():
        return False
    try:
        with zipfile.ZipFile(p, "r") as zf:
            return any(name.endswith(f"/{lib_name}") for name in zf.namelist())
    except zipfile.BadZipFile:
        return False


def build_egress_policy(
    cell: MatrixCell,
    *,
    socks_endpoint: str | None = None,
    turn_endpoint: str | None = None,
    tailnet_cidrs: Sequence[str] = ("100.64.0.0/10",),
    portal_endpoint: str | None = None,
    source_ip: str | None = None,
) -> EgressPolicy:
    """Construct the strict EgressPolicy for a matrix cell."""
    socks_rules = (EndpointRule.parse(socks_endpoint),) if socks_endpoint and cell.binding in ("socks-turn-only", "both") else ()
    turn_rules = (EndpointRule.parse(turn_endpoint),) if turn_endpoint and cell.binding in ("socks-turn-only", "both") else ()
    tailnet_rules = tuple(EndpointRule.parse(c) for c in tailnet_cidrs) if cell.binding in ("tailnet-only", "both") else ()
    portal_rules = (EndpointRule.parse(portal_endpoint),) if portal_endpoint and cell.firewall == "captive-portal" else ()
    return EgressPolicy(
        allowed_socks=socks_rules,
        allowed_turn=turn_rules,
        allowed_tailnet=tailnet_rules,
        allowed_captive_portal=portal_rules,
        source_ip=source_ip,
        tcp_443_only=(cell.firewall == "tcp443-only"),
        ignore_link_local=True,
    )


def clock_commands_for_cell(cell: MatrixCell, seat: str, serial: str | None = None) -> dict[str, list[list[str]]]:
    """Return the clock disable/set/restore command sequence for a clock cell.

    Cells with an empty ``offset_spec`` (non-clock cells) return empty lists.
    ``serial`` (CLI ``--serial``) is threaded into NetnsConfig so every adb
    call uses ``-s``; live restore runs in execute_clock_phase's finally.
    """
    cfg = emu_net.NetnsConfig(seat=seat, serial=serial)
    if not cell.offset_spec:
        return {"save": [], "disable": [], "set": [], "restore": []}
    return {
        # "save" reads are executed (live only) before "disable"; the plan's
        # restore placeholders are substituted with those read-back values by
        # execute_clock_phase -- a dry-run plan executes nothing.
        "save": emu_net.build_clock_read_saved_commands(cfg),
        "disable": emu_net.build_clock_disable_commands(cfg),
        "set": emu_net.build_clock_set_command(cfg, cell.offset_spec),
        "restore": emu_net.build_clock_restore_commands(cfg, "<saved_auto_time>", "<saved_auto_tz>"),
    }


def _capture(cmd: Sequence[str]) -> subprocess.CompletedProcess[str]:
    return subprocess.run(list(cmd), text=True, capture_output=True)


def execute_clock_phase(cell: MatrixCell, cfg: emu_net.NetnsConfig, runner_fn=None, *, evidence_fn=None, now_fn=None, tolerance_s: int = 10):
    """Live-only: save -> disable -> set -> readback assert -> evidence_fn
    -> restore(saved values) -> verify.

    (a) Original auto_time/auto_time_zone are read+saved BEFORE disable.
    Epoch is regenerated here via build_clock_set_command(now_fn=...), never
    taken from a stale plan. runner_fn captures output (not DEVNULL-blind);
    any clock/readback/restore failure prints to stderr and aborts
    SystemExit(2) (clock_matrix.sh safety_abort contract), never swallowed.
    """
    if not cell.offset_spec:
        return evidence_fn() if evidence_fn else None
    run = runner_fn or _capture
    now = now_fn or time.time
    adb = [cfg.adb_bin] + (["-s", cfg.serial] if cfg.serial else [])
    saved_auto_time: str | None = None
    saved_auto_tz: str | None = None

    def _abort(msg: str) -> None:
        print(f"clock phase abort: {msg}", file=sys.stderr)
        raise SystemExit(2)

    def _check(cmd: Sequence[str]) -> subprocess.CompletedProcess[str]:
        res = run(list(cmd))
        if res.returncode != 0:
            detail = (getattr(res, "stderr", "") or "").strip()
            _abort(f"command failed rc={res.returncode}: {' '.join(cmd)}" + (f": {detail}" if detail else ""))
        return res

    def _last_line(res: subprocess.CompletedProcess[str], what: str) -> str:
        try:
            return res.stdout.strip().splitlines()[-1].strip()
        except (ValueError, IndexError, AttributeError):
            _abort(f"unparseable {what} output: {getattr(res, 'stdout', None)!r}")
            raise AssertionError("unreachable")  # _abort always raises

    def _read_saved(res: subprocess.CompletedProcess[str], name: str) -> str:
        val = _last_line(res, f"settings get global {name}")
        if val not in ("0", "1"):
            _abort(f"saved {name}={val!r} is not 0/1; refusing to move the clock")
        return val

    try:
        # (a) READ+save originals BEFORE disable (nothing moved yet, so a
        # failure here needs no restore: saved_* stay None, finally skips).
        save_cmds = emu_net.build_clock_read_saved_commands(cfg)
        saved_auto_time = _read_saved(_check(save_cmds[0]), "auto_time")
        saved_auto_tz = _read_saved(_check(save_cmds[1]), "auto_time_zone")
        for cmd in emu_net.build_clock_disable_commands(cfg):
            _check(cmd)
        target = int(now()) + int(cell.offset_spec)
        set_cmds = emu_net.build_clock_set_command(cfg, cell.offset_spec, now_fn=now)
        _check(set_cmds[0])
        try:
            got = int(_last_line(_check(set_cmds[1]), "date +%s"))
        except ValueError:
            _abort("unparseable set readback (date +%s)")
        if abs(got - target) > tolerance_s:
            _abort(f"set readback {got} not within {tolerance_s}s of target {target}")
        return evidence_fn() if evidence_fn else None
    finally:
        # (b)+(c) Restore the SAVED values, then verify: settings get ==
        # saved AND guest date +%s within tolerance_s of int(now())
        # regenerated at verify time. Mismatch = abort exit 2.
        if saved_auto_time is not None and saved_auto_tz is not None:
            try:
                for cmd in emu_net.build_clock_restore_commands(cfg, saved_auto_time, saved_auto_tz):
                    _check(cmd)
                got_at = _last_line(_check([*adb, "shell", "settings get global auto_time"]), "settings get global auto_time")
                if got_at != saved_auto_time:
                    _abort(f"restore verify: auto_time={got_at!r} != saved {saved_auto_time!r}")
                got_tz = _last_line(_check([*adb, "shell", "settings get global auto_time_zone"]), "settings get global auto_time_zone")
                if got_tz != saved_auto_tz:
                    _abort(f"restore verify: auto_time_zone={got_tz!r} != saved {saved_auto_tz!r}")
                try:
                    got_epoch = int(_last_line(_check([*adb, "shell", "date +%s"]), "date +%s"))
                except ValueError:
                    _abort("unparseable restore-verify date +%s")
                expected_epoch = int(now())
                if abs(got_epoch - expected_epoch) > tolerance_s:
                    _abort(f"restore verify: guest date +%s={got_epoch} not within {tolerance_s}s of expected {expected_epoch}")
            except SystemExit:
                raise
            except Exception as exc:
                print(f"clock phase abort: restore/verify failed: {exc}", file=sys.stderr)
                raise SystemExit(2) from exc


def evaluate_cell_evidence(
    cell: MatrixCell,
    *,
    log_text: str,
    stats_text: str = "",
    pcap_path: str | Path | None = None,
    policy: EgressPolicy | None = None,
    peer_probe_result: tuple[bool, str] | None = None,
    peer_probe_same_uid_result: tuple[bool, str] | None = None,
    fault_exercised: bool = True,
    reinvite_count: int = 0,
    turn_alloc_delta: int = 0,
) -> tuple[str, int | str, int | str, int | str, str]:
    """Compute an honest ``(status, rx, tx, leaks, reason)`` verdict."""
    safe_log = redact_secrets(log_text)
    leaks: int | str = "-"
    leak_detail = ""
    if pcap_path and policy is not None and Path(pcap_path).is_file():
        report = audit_pcap(pcap_path, policy)
        leaks = len(report.findings)
        if not report.clean:
            cats = ",".join(f"{k}={v}" for k, v in sorted(report.counts_by_category.items()))
            leak_detail = f"pcap leaks: {cats}"

    counters = parse_media_counters(stats_text) or parse_media_counters(safe_log)
    rx: int | str = counters[0] if counters else "-"
    tx: int | str = counters[1] if counters else "-"

    if cell.expect == "peer_refused":
        if peer_probe_result is None:
            return "BLOCKED", rx, tx, leaks, "no active relay port observed to probe (#475/#491)"
        refused, detail = peer_probe_result
        if not refused:
            return "FAIL", rx, tx, leaks, detail
        # #491: foreign UID/socket must be refused; same-UID app control must still be allowed.
        if peer_probe_same_uid_result is None:
            return "BLOCKED", rx, tx, leaks, f"{detail}; missing same-UID allowed-control probe evidence"
        same_allowed, same_detail = peer_probe_same_uid_result
        if not same_allowed:
            return "FAIL", rx, tx, leaks, f"{detail}; same-UID control unexpectedly refused: {same_detail}"
        return "PASS", rx, tx, leaks, f"{detail}; same-UID control allowed: {same_detail}"

    # Never mark a stub unimplemented-capability refusal as PASS on negative tests!
    stub_match = STUB_REFUSAL_RE.search(safe_log)
    if stub_match and not fault_exercised:
        return "BLOCKED", rx, tx, leaks, f"unimplemented gate refused before fault ({stub_match.group(1)})"

    if cell.expect == "offline_with_reason_no_direct":
        if stub_match and cell.scenario in ("wrong-socks-creds", "socks-down-mid-call", "turn-refused"):
            return "BLOCKED", rx, tx, leaks, f"build refused before dialing path ({stub_match.group(1)})"
        ok, reason = evaluate_fail_closed(safe_log)
        if leak_detail:
            return "FAIL", rx, tx, leaks, f"{reason}; {leak_detail}"
        return ("PASS" if ok else "FAIL"), rx, tx, leaks, reason

    if leak_detail:
        return "FAIL", rx, tx, leaks, leak_detail

    if stub_match:
        return "BLOCKED", rx, tx, leaks, f"path refused by build ({stub_match.group(1)})"

    if cell.expect == "reallocate_and_reinvite":
        if counters is None or counters[0] <= 0 or counters[1] <= 0:
            return "FAIL", rx, tx, leaks, "post-handoff media RX/TX did not both exceed 0"
        if reinvite_count < 1:
            return "FAIL", rx, tx, leaks, f"expected re-INVITE >= 1 after handoff, saw {reinvite_count}"
        if cell.binding in ("socks-turn-only", "both") and turn_alloc_delta < 1:
            return "FAIL", rx, tx, leaks, f"expected fresh TURN allocation >= 1 after handoff, saw {turn_alloc_delta}"
        return "PASS", rx, tx, leaks, f"handoff ok: reinvite={reinvite_count} turn_alloc_delta={turn_alloc_delta}"

    if counters is None:
        return "FAIL", rx, tx, leaks, "missing RX/TX media counters"
    if counters[0] <= 0 or counters[1] <= 0:
        return "FAIL", rx, tx, leaks, f"one-way or zero media (RX={counters[0]}, TX={counters[1]})"
    return "PASS", rx, tx, leaks, "connected with RX/TX > 0 and clean egress pcap"


def _preflight_blockers(
    cell: MatrixCell,
    *,
    mode: str,
    apk_path: str | None,
    secrets_map: Mapping[str, str],
) -> str | None:
    if cell.engine == "baresip" and apk_path and not apk_has_native_lib(apk_path, "libbaresip.so"):
        return "libbaresip.so not bundled in APK (pending #44/#21)"
    if mode == "live" and cell.binding in ("socks-turn-only", "both"):
        if not secrets_map.get("socks_host") or not secrets_map.get("turn_host"):
            return "live socks_host/turn_host not supplied (pending AGY-1 / #472)"
    if mode == "live" and cell.binding in ("tailnet-only", "both"):
        if not (secrets_map.get("tailnet_auth_key") or os.environ.get("ES_TAILNET_READY") == "1"):
            return "live tailnet auth/login not provisioned for emulator (set tailnet_auth_key or ES_TAILNET_READY=1)"
    return None


def _run_remote_or_local_evidence(
    cell: MatrixCell,
    *,
    mode: str,
    seat: str,
    apk_path: str | None,
    secrets_map: Mapping[str, str],
    out_dir: Path,
    dry_run: bool,
    serial: str | None = None,
    _skip_clock: bool = False,
) -> CellResult:
    blocker = _preflight_blockers(cell, mode=mode, apk_path=apk_path, secrets_map=secrets_map)
    if blocker:
        return CellResult(
            cell_id=cell.cell_id,
            engine=cell.engine,
            binding=cell.binding,
            scenario=cell.scenario,
            mode=mode,
            seat=seat,
            status="BLOCKED",
            reason=blocker,
            evidence_dir=str(out_dir),
        )

    cfg = emu_net.NetnsConfig(seat=seat, serial=serial)
    if dry_run:
        plan = {
            "cell": cell.to_dict(),
            "netns_create": emu_net.build_create_commands(cfg),
            "firewall": emu_net.build_firewall_commands(cfg, cell.firewall),
            "tcpdump": emu_net.build_tcpdump_command(cfg, out_dir / "egress.pcap"),
            "teardown": emu_net.build_teardown_commands(cfg),
            "clock": clock_commands_for_cell(cell, seat, serial=serial),
        }
        out_dir.mkdir(parents=True, exist_ok=True)
        (out_dir / "plan.json").write_text(json.dumps(plan, indent=2), encoding="utf-8")
        return CellResult(
            cell_id=cell.cell_id,
            engine=cell.engine,
            binding=cell.binding,
            scenario=cell.scenario,
            mode=mode,
            seat=seat,
            status="SKIP",
            reason="dry-run plan written to plan.json",
            evidence_dir=str(out_dir),
        )

    if mode == "live" and serial and cell.offset_spec and not _skip_clock:
        # Live clock only: flagged re-entry runs the unchanged audit below as evidence_fn.
        return execute_clock_phase(cell, cfg, None, evidence_fn=lambda: _run_remote_or_local_evidence(
            cell, mode=mode, seat=seat, apk_path=apk_path, secrets_map=secrets_map, out_dir=out_dir, dry_run=False, serial=serial, _skip_clock=True))

    # Check if an evidence bundle was pre-captured into out_dir (for offline re-audit)
    log_file = out_dir / "logcat.txt"
    stats_file = out_dir / "stats.txt"
    pcap_file = out_dir / "egress.pcap"
    if log_file.is_file():
        policy = build_egress_policy(
            cell,
            socks_endpoint=(
                f"{secrets_map['socks_host']}:{secrets_map.get('socks_port', '443')}/tcp"
                if secrets_map.get("socks_host")
                else None
            ),
            turn_endpoint=(
                f"{secrets_map['turn_host']}:{secrets_map.get('turn_port', '443')}/tcp"
                if secrets_map.get("turn_host")
                else None
            ),
            source_ip=cfg.ip_a,
        )
        peer_probe_result = None
        peer_probe_same_uid_result = None
        probe_file = out_dir / "peer_probe.json"
        if probe_file.is_file():
            try:
                probe = json.loads(probe_file.read_text(encoding="utf-8"))
                if isinstance(probe, dict):
                    if "refused" in probe and "detail" in probe:
                        peer_probe_result = (bool(probe["refused"]), str(probe["detail"]))
                    if "same_uid_allowed" in probe and "same_uid_detail" in probe:
                        peer_probe_same_uid_result = (
                            bool(probe["same_uid_allowed"]),
                            str(probe["same_uid_detail"]),
                        )
            except Exception as exc:
                peer_probe_result = (False, f"invalid peer_probe.json: {exc}")
        status, rx, tx, leaks, reason = evaluate_cell_evidence(
            cell,
            log_text=log_file.read_text(encoding="utf-8", errors="replace"),
            stats_text=stats_file.read_text(encoding="utf-8", errors="replace") if stats_file.is_file() else "",
            pcap_path=pcap_file if pcap_file.is_file() else None,
            policy=policy,
            peer_probe_result=peer_probe_result,
            peer_probe_same_uid_result=peer_probe_same_uid_result,
        )
        return CellResult(
            cell_id=cell.cell_id,
            engine=cell.engine,
            binding=cell.binding,
            scenario=cell.scenario,
            mode=mode,
            seat=seat,
            status=status,
            rx_packets=rx,
            tx_packets=tx,
            leak_count=leaks,
            reason=reason,
            evidence_dir=str(out_dir),
        )

    return CellResult(
        cell_id=cell.cell_id,
        engine=cell.engine,
        binding=cell.binding,
        scenario=cell.scenario,
        mode=mode,
        seat=seat,
        status="BLOCKED",
        reason="no live adb/emulator execution evidence in --results-dir (pass --dry-run or run on seat VM with emulator)",
        evidence_dir=str(out_dir),
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run EvenSteven emulator network-path test matrix.")
    sub = parser.add_subparsers(dest="cmd", required=True)

    def add_common(p: argparse.ArgumentParser) -> None:
        p.add_argument("--mode", default="synthetic", choices=("synthetic", "live"))
        p.add_argument("--seat", default="138")
        p.add_argument("--serial", default=None, help="adb -s serial for live clock cells")
        p.add_argument("--apk", default=None)
        p.add_argument("--secrets-file", default=None, help="Mode-0600 JSON creds file (never printed)")
        p.add_argument("--results-dir", default="net-matrix-results")
        p.add_argument("--dry-run", action="store_true")
        p.add_argument("--json", action="store_true")
        p.add_argument("--table", action="store_true")

    p_run = sub.add_parser("run", help="Run a single matrix cell")
    p_run.add_argument("cell_id")
    add_common(p_run)

    p_batch = sub.add_parser("batch", help="Run multiple matrix cells")
    p_batch.add_argument("--engine", action="append", choices=ENGINES, default=None)
    p_batch.add_argument("--binding", action="append", choices=BINDINGS, default=None)
    add_common(p_batch)

    args = parser.parse_args(argv)
    secrets_map = load_secrets_file(args.secrets_file)
    if args.cmd == "run":
        cells = [get_cell(args.cell_id)]
    else:
        cells = build_matrix(
            engines=tuple(args.engine) if args.engine else ENGINES,
            bindings=tuple(args.binding) if args.binding else BINDINGS,
        )

    base_out = Path(args.results_dir)
    results: list[CellResult] = []
    for cell in cells:
        out_dir = base_out / cell.cell_id
        res = _run_remote_or_local_evidence(
            cell,
            mode=args.mode,
            seat=args.seat,
            apk_path=args.apk,
            secrets_map=secrets_map,
            out_dir=out_dir,
            dry_run=args.dry_run,
            serial=args.serial,
        )
        out_dir.mkdir(parents=True, exist_ok=True)
        (out_dir / "result.json").write_text(json.dumps(res.to_dict(), indent=2), encoding="utf-8")
        results.append(res)

    if args.json:
        print(json.dumps([r.to_dict() for r in results], indent=2))
    elif args.table or args.cmd == "batch":
        print(render_results_table([r.to_dict() for r in results]))
    else:
        r = results[0]
        print(f"{r.cell_id}: {r.status} rx={r.rx_packets} tx={r.tx_packets} leaks={r.leak_count} ({r.reason})")

    return 1 if any(r.status == "FAIL" for r in results) else 0


if __name__ == "__main__":
    raise SystemExit(main())
