"""Reusable emulator network-path test matrix for EvenSteven (issue #481).

Pure Python 3 standard library package covering both SIP engines
(linphone, baresip) across network bindings (tailnet-only, socks-turn-only,
both), egress leak pcap auditing, eduroam-like TCP-443 firewall checks,
Wi-Fi <-> LTE handoff checks, loopback peer refusal (#475), and fail-closed
negative cases.

Import submodules directly (e.g. ``from scripts.net_matrix.matrix import ...``)
so ``python3 -m scripts.net_matrix.matrix`` runs without a runpy warning.
"""

