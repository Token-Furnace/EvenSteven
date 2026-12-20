"""Per-emulator network namespace, firewall, pcap, and handoff helper (issue #481).

Isolates each emulator inside its own Linux network namespace + veth pair so
TCP-443-only firewalling, captive-portal redirection, mid-call endpoint drops,
and egress ``tcpdump`` NEVER touch the shared worker VM's SSH or Furnace links.
"""

from __future__ import annotations

from dataclasses import dataclass
import subprocess
from pathlib import Path
import time
from typing import Sequence


# Allowed clock-offset specifications (signed seconds since "now"). These are
# the only offsets the issue #598 clock cells may sweep. -31536000 is -1 year,
# +86400 is +1 day.
CLOCK_OFFSETS: tuple[str, ...] = ("+141", "-141", "+600", "+86400", "-31536000")


@dataclass(frozen=True)
class NetnsConfig:
    seat: str
    subnet_octet: int = 99
    emu_ip_a: str | None = None
    emu_ip_b: str | None = None
    adb_bin: str = "adb"
    serial: str | None = None

    @property
    def ns_name(self) -> str:
        return f"es-emu-{self.seat}"

    @property
    def veth_host(self) -> str:
        return f"veth-h-{self.seat}"[:15]

    @property
    def veth_emu(self) -> str:
        return f"veth-e-{self.seat}"[:15]

    @property
    def host_ip(self) -> str:
        s = int(self.seat) % 200
        return f"10.{self.subnet_octet}.{s}.1"

    @property
    def ip_a(self) -> str:
        s = int(self.seat) % 200
        return self.emu_ip_a or f"10.{self.subnet_octet}.{s}.2"

    @property
    def ip_b(self) -> str:
        s = int(self.seat) % 200
        return self.emu_ip_b or f"10.{self.subnet_octet}.{s}.3"


def build_create_commands(cfg: NetnsConfig, uplink_iface: str = "ens2") -> list[list[str]]:
    """Return sudo commands creating the isolated netns + veth + NAT."""
    return [
        ["sudo", "ip", "netns", "add", cfg.ns_name],
        ["sudo", "ip", "link", "add", cfg.veth_host, "type", "veth", "peer", "name", cfg.veth_emu],
        ["sudo", "ip", "link", "set", cfg.veth_emu, "netns", cfg.ns_name],
        ["sudo", "ip", "addr", "add", f"{cfg.host_ip}/24", "dev", cfg.veth_host],
        ["sudo", "ip", "link", "set", cfg.veth_host, "up"],
        ["sudo", "ip", "netns", "exec", cfg.ns_name, "ip", "link", "set", "lo", "up"],
        ["sudo", "ip", "netns", "exec", cfg.ns_name, "ip", "addr", "add", f"{cfg.ip_a}/24", "dev", cfg.veth_emu],
        ["sudo", "ip", "netns", "exec", cfg.ns_name, "ip", "link", "set", cfg.veth_emu, "up"],
        ["sudo", "ip", "netns", "exec", cfg.ns_name, "ip", "route", "add", "default", "via", cfg.host_ip],
        ["sudo", "sysctl", "-w", "net.ipv4.ip_forward=1"],
        ["sudo", "iptables", "-t", "nat", "-A", "POSTROUTING", "-s", f"{cfg.host_ip}/24", "-o", uplink_iface, "-j", "MASQUERADE"],
        ["sudo", "iptables", "-N", f"ESFW_{cfg.seat}"],
        ["sudo", "iptables", "-I", "FORWARD", "1", "-i", cfg.veth_host, "-j", f"ESFW_{cfg.seat}"],
        ["sudo", "iptables", "-I", "INPUT", "1", "-i", cfg.veth_host, "-j", f"ESFW_{cfg.seat}"],
        ["sudo", "iptables", "-A", f"ESFW_{cfg.seat}", "-m", "conntrack", "--ctstate", "ESTABLISHED,RELATED", "-j", "ACCEPT"],
    ]


def build_firewall_commands(
    cfg: NetnsConfig,
    profile: str,
    *,
    portal_ip: str | None = None,
    portal_port: int = 80,
) -> list[list[str]]:
    """Return sudo commands enforcing a firewall profile strictly on ESFW_<seat>."""
    chain = f"ESFW_{cfg.seat}"
    cmds: list[list[str]] = [
        ["sudo", "iptables", "-F", chain],
        ["sudo", "iptables", "-A", chain, "-m", "conntrack", "--ctstate", "ESTABLISHED,RELATED", "-j", "ACCEPT"],
    ]
    if profile == "open":
        cmds.append(["sudo", "iptables", "-A", chain, "-j", "ACCEPT"])
    elif profile == "tcp443-only":
        cmds.append(["sudo", "iptables", "-A", chain, "-p", "tcp", "--dport", "443", "-j", "ACCEPT"])
        cmds.append(["sudo", "iptables", "-A", chain, "-j", "DROP"])
    elif profile == "captive-portal":
        if portal_ip:
            cmds.append(["sudo", "iptables", "-A", chain, "-p", "tcp", "-d", portal_ip, "--dport", str(portal_port), "-j", "ACCEPT"])
        cmds.append(["sudo", "iptables", "-A", chain, "-j", "DROP"])
    else:
        raise ValueError(f"unknown firewall profile: {profile}")
    return cmds


def build_drop_endpoint_commands(cfg: NetnsConfig, ip: str, port: int, proto: str = "tcp") -> list[list[str]]:
    """Insert a DROP rule at the top of ESFW_<seat> to simulate mid-call path loss."""
    chain = f"ESFW_{cfg.seat}"
    return [
        ["sudo", "iptables", "-I", chain, "1", "-p", proto, "-d", ip, "--dport", str(port), "-j", "DROP"],
    ]


def build_handoff_commands(cfg: NetnsConfig, target_ip: str, old_ip: str) -> list[list[str]]:
    """Flip the netns veth IP to simulate a Wi-Fi <-> LTE NAT tuple change."""
    return [
        ["sudo", "ip", "netns", "exec", cfg.ns_name, "ip", "addr", "del", f"{old_ip}/24", "dev", cfg.veth_emu],
        ["sudo", "ip", "netns", "exec", cfg.ns_name, "ip", "addr", "add", f"{target_ip}/24", "dev", cfg.veth_emu],
        ["sudo", "ip", "netns", "exec", cfg.ns_name, "ip", "route", "replace", "default", "via", cfg.host_ip],
    ]


def build_teardown_commands(cfg: NetnsConfig, uplink_iface: str = "ens2") -> list[list[str]]:
    """Return best-effort sudo commands removing the netns, veth, and firewall chain."""
    chain = f"ESFW_{cfg.seat}"
    return [
        ["sudo", "iptables", "-D", "FORWARD", "-i", cfg.veth_host, "-j", chain],
        ["sudo", "iptables", "-D", "INPUT", "-i", cfg.veth_host, "-j", chain],
        ["sudo", "iptables", "-F", chain],
        ["sudo", "iptables", "-X", chain],
        ["sudo", "iptables", "-t", "nat", "-D", "POSTROUTING", "-s", f"{cfg.host_ip}/24", "-o", uplink_iface, "-j", "MASQUERADE"],
        ["sudo", "ip", "link", "del", cfg.veth_host],
        ["sudo", "ip", "netns", "del", cfg.ns_name],
    ]


def build_tcpdump_command(cfg: NetnsConfig, out_pcap: str | Path) -> list[str]:
    """Capture 100% of emulator egress/ingress strictly on the isolated veth."""
    return ["sudo", "tcpdump", "-U", "-i", cfg.veth_host, "-s", "0", "-w", str(out_pcap)]


def build_emulator_command(
    cfg: NetnsConfig,
    *,
    emulator_bin: str = "/opt/android-sdk/emulator/emulator",
    avd_name: str = "esapptest",
    port: int = 5570,
    memory_mb: int = 2048,
    dns_server: str = "1.1.1.1",
    user: str = "androidlab",
) -> list[str]:
    """Launch a headless AVD inside the isolated netns with explicit DNS egress.

    Passing ``-dns-server`` ensures any guest DNS lookup leaves ``veth-e-<seat>``
    so ``tcpdump`` and ``ESFW_<seat>`` observe it instead of losing it to the
    host's unreachable ``127.0.0.53``.
    """
    return [
        "sudo", "ip", "netns", "exec", cfg.ns_name,
        "sudo", "-u", user,
        emulator_bin,
        "-avd", avd_name,
        "-port", str(port),
        "-no-window",
        "-no-audio",
        "-gpu", "swiftshader_indirect",
        "-no-snapshot",
        "-no-boot-anim",
        "-memory", str(memory_mb),
        "-dns-server", dns_server,
    ]


def _adb(cfg: NetnsConfig) -> list[str]:
    """Build the adb invocation prefix for ``cfg`` (optional -s serial)."""
    return [cfg.adb_bin] + (["-s", cfg.serial] if cfg.serial else [])


def _parse_offset_seconds(offset_spec: str) -> int:
    """Parse a signed-seconds offset spec (e.g. ``"+141"``, ``"-31536000"``).

    Only the offsets in :data:`CLOCK_OFFSETS` are accepted.
    """
    if not offset_spec or offset_spec[0] not in "+-":
        raise ValueError(f"invalid offset_spec (must start with '+' or '-'): {offset_spec!r}")
    if offset_spec not in CLOCK_OFFSETS:
        raise ValueError(f"offset_spec not in allowed set {CLOCK_OFFSETS}: {offset_spec!r}")
    return int(offset_spec)  # int() understands the leading sign


def build_clock_disable_commands(cfg: NetnsConfig) -> list[list[str]]:
    """Disable automatic time and automatic time-zone on the emulator.

    Proven clock-set method (issue #598 context, VM136):
    ``adb root; settings put global auto_time 0/auto_time_zone 0`` so a manual
    ``date`` set sticks. Returns the command list.
    """
    adb = _adb(cfg)
    return [
        [*adb, "root"],
        [*adb, "shell", "settings put global auto_time 0"],
        [*adb, "shell", "settings put global auto_time_zone 0"],
    ]


def build_clock_set_command(cfg: NetnsConfig, offset_spec: str, *, now_fn=None) -> list[list[str]]:
    """Set the emulator wall clock to ``now + offset_spec`` seconds.

    Uses ``adb shell date -D @%s @<epoch>`` (the proven VM136 form) followed by
    a read-back of ``date +%s``. Epoch is regenerated on each call via
    ``now_fn`` (default ``time.time``) so live execution never uses a stale plan.
    """
    seconds = _parse_offset_seconds(offset_spec)
    epoch = int(now_fn() if now_fn is not None else time.time()) + seconds
    adb = _adb(cfg)
    return [
        [*adb, "shell", f"date -D @%s @{epoch}"],
        [*adb, "shell", "date +%s"],
    ]


def build_clock_read_saved_commands(cfg: NetnsConfig) -> list[list[str]]:
    """Read the current ``auto_time``/``auto_time_zone`` values (save step).

    Live clock execution MUST run these before any disable put and restore
    exactly the values read here (mirrors ``scripts/clock_matrix.sh``
    SAVED_AUTO_TIME/SAVED_AUTO_TZ), never a hard-coded ``1``.
    """
    adb = _adb(cfg)
    return [
        [*adb, "shell", "settings get global auto_time"],
        [*adb, "shell", "settings get global auto_time_zone"],
    ]


def build_clock_restore_commands(
    cfg: NetnsConfig, saved_auto_time: str, saved_auto_tz: str
) -> list[list[str]]:
    """Restore the SAVED ``auto_time``/``auto_time_zone`` values (finally).

    ``saved_auto_time``/``saved_auto_tz`` are the values read back by
    :func:`build_clock_read_saved_commands` before disable (``"0"``/``"1"``
    on a live device; a ``"<saved_...>"`` placeholder only in a dry-run plan,
    which executes nothing). Every clock cell MUST run these in a
    ``finally``/teardown block so the original settings are restored even
    when the cell fails.
    """
    for name, value in (("auto_time", saved_auto_time), ("auto_time_zone", saved_auto_tz)):
        if not value or any(c.isspace() for c in value):
            raise ValueError(f"invalid saved {name} value: {value!r}")
    adb = _adb(cfg)
    return [
        [*adb, "shell", f"settings put global auto_time {saved_auto_time}"],
        [*adb, "shell", f"settings put global auto_time_zone {saved_auto_tz}"],
    ]


def run_commands(cmds: Sequence[Sequence[str]], *, ignore_errors: bool = False) -> None:
    for cmd in cmds:
        subprocess.run(list(cmd), check=not ignore_errors, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def probe_loopback_refusal(adb_bin: str, serial: str, port: int) -> tuple[bool, str]:
    """Attempt a connection from adb shell (non-app UID 2000) to 127.0.0.1:<port>.

    Returns ``(refused, detail)``. A peer-hardened relay (#475/#491) must close
    or refuse the foreign socket instead of letting it read/write SIP frames.
    """
    if not (1 <= port <= 65535):
        raise ValueError(f"invalid port: {port}")
    sip_req = (
        "OPTIONS sip:probe@127.0.0.1 SIP/2.0\\r\\n"
        "Via: SIP/2.0/TCP 127.0.0.1:9999\\r\\n"
        "From: <sip:probe@127.0.0.1>;tag=p1\\r\\n"
        "To: <sip:probe@127.0.0.1>\\r\\n"
        "Call-ID: probe1\\r\\n"
        "CSeq: 1 OPTIONS\\r\\n"
        "Content-Length: 0\\r\\n\\r\\n"
    )
    cmd = [
        adb_bin, "-s", serial, "shell",
        f"timeout 6 sh -c \"printf '{sip_req}' | toybox nc -w 3 127.0.0.1 {port}\"; echo RC=$?",
    ]
    res = subprocess.run(cmd, capture_output=True, text=True, timeout=20)
    out = (res.stdout + res.stderr).strip()
    if "SIP/2.0" in out:
        return False, "foreign loopback socket received SIP response (NOT refused)"
    return True, f"foreign loopback probe closed/refused ({out.splitlines()[-1] if out else 'empty'})"
