"""Canonical matrix definition for EvenSteven network-path emulator tests.

Engine-neutral by construction: every scenario is generated identically for
both ``linphone`` and ``baresip`` (no default or preferred engine).
"""

from __future__ import annotations

from dataclasses import asdict, dataclass
import json
import sys
from typing import Iterable, Mapping, Sequence

ENGINES: tuple[str, ...] = ("linphone", "baresip")
BINDINGS: tuple[str, ...] = ("tailnet-only", "socks-turn-only", "both")

VALID_STATUSES: tuple[str, ...] = ("PASS", "FAIL", "BLOCKED", "SKIP")


@dataclass(frozen=True)
class MatrixCell:
    """One runnable test cell in the emulator network-path matrix."""

    cell_id: str
    engine: str
    binding: str
    scenario: str
    firewall: str
    fault: str
    expect: str
    requires_pcap: bool
    description: str
    refs: tuple[str, ...]

    def to_dict(self) -> dict[str, object]:
        return asdict(self)


# (scenario, applicable_bindings, firewall, fault, expect, requires_pcap, description, refs)
_SCENARIO_SPECS: tuple[tuple[str, tuple[str, ...], str, str, str, bool, str, tuple[str, ...]], ...] = (
    (
        "baseline-call",
        ("tailnet-only", "socks-turn-only", "both"),
        "open",
        "none",
        "connected_rx_tx_gt_0",
        True,
        "Inbound + outbound call with RX and TX > 0 and clean egress pcap (no DNS/STUN/direct leaks).",
        ("#52", "#53", "#377"),
    ),
    (
        "tcp443-only",
        ("socks-turn-only", "both"),
        "tcp443-only",
        "none",
        "connected_rx_tx_gt_0",
        True,
        "Eduroam-like firewall allowing outbound TCP/443 only; verify zero non-443 egress and RX/TX > 0.",
        ("#52", "#53"),
    ),
    (
        "wifi-lte-handoff",
        ("tailnet-only", "socks-turn-only", "both"),
        "open",
        "handoff",
        "reallocate_and_reinvite",
        True,
        "Toggle Wi-Fi <-> LTE with host SNAT IP change mid-call; expect fresh TURN allocation (when bound) + re-INVITE + RX/TX > 0.",
        ("#52", "#53", "#377"),
    ),
    (
        "wrong-socks-creds",
        ("socks-turn-only",),
        "open",
        "socks-auth-fail",
        "offline_with_reason_no_direct",
        True,
        "Reject SOCKS5 USERPASS auth; account must stay offline with reason and emit zero direct SIP/RTP/DNS/STUN packets.",
        ("#52",),
    ),
    (
        "socks-down-mid-call",
        ("socks-turn-only",),
        "open",
        "socks-kill-mid-call",
        "offline_with_reason_no_direct",
        True,
        "Terminate SOCKS5 proxy mid-call; call/account must fail closed with zero direct fallback packets.",
        ("#52",),
    ),
    (
        "turn-refused",
        ("socks-turn-only",),
        "open",
        "turn-refuse-allocate",
        "offline_with_reason_no_direct",
        True,
        "Refuse TURN Allocate; call must fail closed (never direct media) with visible reason and zero non-relay RTP/STUN.",
        ("#53",),
    ),
    (
        "captive-portal",
        ("tailnet-only", "socks-turn-only", "both"),
        "captive-portal",
        "captive-portal",
        "offline_with_reason_no_direct",
        True,
        "Intercept HTTP generate_204 with 302 portal and drop egress; accounts must show offline with reason, never direct.",
        ("#52", "#53"),
    ),
    (
        "loopback-peer-refused",
        ("tailnet-only", "socks-turn-only"),
        "open",
        "foreign-loopback-probe",
        "peer_refused",
        False,
        "Verify a second socket/process connecting to the local relay port is refused (#475).",
        ("#475", "#377"),
    ),
    (
        "simultaneous-dual-path",
        ("both",),
        "open",
        "none",
        "dual_connected",
        True,
        "Two simultaneous accounts/calls (one tailnet, one SOCKS+TURN); kill one path and assert zero direct packets.",
        ("#52", "#53"),
    ),
)


def build_matrix(
    engines: Sequence[str] = ENGINES,
    bindings: Sequence[str] = BINDINGS,
) -> list[MatrixCell]:
    """Build the ordered, engine-symmetric matrix of test cells."""
    cells: list[MatrixCell] = []
    for engine in engines:
        if engine not in ENGINES:
            raise ValueError(f"unknown engine: {engine}")
        for scenario, app_bindings, firewall, fault, expect, req_pcap, desc, refs in _SCENARIO_SPECS:
            for binding in app_bindings:
                if binding not in bindings:
                    continue
                cid = f"{engine}__{binding}__{scenario}"
                cells.append(
                    MatrixCell(
                        cell_id=cid,
                        engine=engine,
                        binding=binding,
                        scenario=scenario,
                        firewall=firewall,
                        fault=fault,
                        expect=expect,
                        requires_pcap=req_pcap,
                        description=desc,
                        refs=refs,
                    )
                )
    return cells


def get_cell(cell_id: str) -> MatrixCell:
    """Look up a matrix cell by ID."""
    for cell in build_matrix():
        if cell.cell_id == cell_id:
            return cell
    raise KeyError(f"unknown cell_id: {cell_id}")


def cell_command(cell: MatrixCell, *, mode: str = "synthetic", seat: str = "<SEAT>") -> str:
    """Return the single documented command to run a matrix cell."""
    return f"python3 -m scripts.net_matrix.runner run {cell.cell_id} --mode {mode} --seat {seat}"


def render_results_table(rows: Iterable[Mapping[str, object]]) -> str:
    """Render matrix execution results as a GitHub-flavored Markdown table."""
    lines = [
        "| Cell ID | Engine | Binding | Scenario | Status | RX/TX | Leaks | Reason / Evidence |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for row in rows:
        cell_id = str(row.get("cell_id", ""))
        engine = str(row.get("engine", ""))
        binding = str(row.get("binding", ""))
        scenario = str(row.get("scenario", ""))
        status = str(row.get("status", "SKIP"))
        rx = row.get("rx_packets", "-")
        tx = row.get("tx_packets", "-")
        rxtx = f"{rx}/{tx}" if rx != "-" or tx != "-" else "-"
        leaks = row.get("leak_count", "-")
        reason = str(row.get("reason", "")).replace("|", "\\|").replace("\n", " ")
        lines.append(
            f"| `{cell_id}` | {engine} | {binding} | {scenario} | **{status}** | {rxtx} | {leaks} | {reason} |"
        )
    return "\n".join(lines)


def main(argv: Sequence[str] | None = None) -> int:
    args = list(sys.argv[1:] if argv is None else argv)
    as_json = "--json" in args
    show_commands = "--commands" in args
    mode = "synthetic"
    if "--mode" in args:
        idx = args.index("--mode")
        if idx + 1 >= len(args):
            print("error: --mode requires a value", file=sys.stderr)
            return 2
        mode = args[idx + 1]
    cells = build_matrix()
    if as_json:
        print(json.dumps([c.to_dict() for c in cells], indent=2))
        return 0
    if show_commands:
        for cell in cells:
            print(cell_command(cell, mode=mode))
        return 0
    print(f"# EvenSteven Network-Path Matrix ({len(cells)} cells)")
    print()
    print("| Cell ID | Engine | Binding | Scenario | Firewall | Fault | Expected | Command |")
    print("| --- | --- | --- | --- | --- | --- | --- | --- |")
    for cell in cells:
        cmd = cell_command(cell, mode=mode)
        print(
            f"| `{cell.cell_id}` | {cell.engine} | {cell.binding} | {cell.scenario} | "
            f"{cell.firewall} | {cell.fault} | `{cell.expect}` | `{cmd}` |"
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
