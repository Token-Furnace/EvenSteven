#!/usr/bin/env python3
"""parity750_check.py

Judge a captured wire ``seen`` JSON against the #750 "grey + reason"
requirements (Steve ruling):

  down line  -> GREY (disabled) call button before tap
              + one short inline reason line under the dialpad naming the
                line ('Lab 6013 is offline' style)
              + TalkBack reads the reason
              + NO modal
  SIP down  = not registered/online.  SIM down = no service/airplane/absent.

Stdlib-only Python.

CLI:
    parity750_check.py SEEN_JSON --case offline-sip|sim-selected|online
        [--selected-label LABEL] [--json]

Parses the wire seenTree (top-level or ``result``-wrapped):
    accounts[], telemetry{selectedLineId, linesCount}, nodes[] (recursive
    children), dialogStack, call.

Assertions (each printed PASS/FAIL with an evidence snippet; exit 0 iff all
applicable assertions pass):
    A1  accounts contains the selected line (telemetry.selectedLineId matches
        sip:<account id> or a sim line id form) -- report registration/enabled.
    A2  (offline-sip / sim-selected) selected account registration != registered
        AND the dialpad SIP call button node (any of
        dialpad_sip_audio_button, dialpad_sip_video_button,
        dialpad_single_pill_call_button, dialpad_single_circular_call_button,
        dialpad_dual_sip_audio_button) has enabled == false.
    A3  reason visible: some node text/contentDescription/stateDescription
        matches the reason-word family AND contains the selected label (or an
        account username/domain-ish token if no label). "offline" wording alone
        without the label counts as PARTIAL (reported separately as
        REASON_WORDING_ONLY).
    A4  reason TalkBack-readable: the call button node itself OR the reason
        node carries contentDescription/stateDescription containing the reason
        wording (reports which carrier).
    A5  no modal: dialogStack holds nothing but dialpad_sheet/settings_sheet
        (unexpected entries are flagged by name and printed).
    A6  (online) selected registered line -> its call button enabled == true
        after a number is typed (dialpad_number_textfield value non-empty if
        present).

Output: human lines by default; --json emits a compact JSON report to stdout.
Exit codes: 0 = all pass, 1 = any applicable fail, 2 = usage/parse error.
"""

import argparse
import json
import re
import sys

# ---------------------------------------------------------------------------
# Constants
# ---------------------------------------------------------------------------

CASES = ("offline-sip", "sim-selected", "online")

# SIP call button refs (check ANY present).
BUTTON_REFS = (
    "dialpad_sip_audio_button",
    "dialpad_sip_video_button",
    "dialpad_single_pill_call_button",
    "dialpad_single_circular_call_button",
    "dialpad_dual_sip_audio_button",
)

NUMBER_TEXTFIELD_REF = "dialpad_number_textfield"

# Dialogs that are acceptable on the dialpad screen; anything else is a modal.
ALLOWED_DIALOGS = {"dialpad_sheet", "settings_sheet"}

# Reason-wording family (case-insensitive).
REASON_RE = re.compile(
    r"(offline|not registered|unavailable|no service|airplane|absent|went offline)",
    re.IGNORECASE,
)

REGISTERED = "registered"

# Invisible "tag" characters the wire sometimes embeds around labels (e.g.
# "Select line: \uE00xLab6013Dead\uE00x"). Stripped before matching.
_TAG_RE = re.compile(r"[\uE000-\uF8FF]")


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------

def _fail(msg):
    print(f"parity750_check: error: {msg}", file=sys.stderr)
    sys.exit(2)


def normalize(s):
    """Strip tag/control chars and collapse whitespace for matching."""
    if s is None:
        return ""
    s = _TAG_RE.sub("", str(s))
    s = re.sub(r"\s+", " ", s)
    return s.strip()


def node_text_fields(node):
    """Yield (field_name, value) for the human-readable fields of a node."""
    for field in ("text", "contentDescription", "stateDescription"):
        v = node.get(field)
        if isinstance(v, str):
            yield field, v


def iter_nodes(nodes):
    """Recursively yield every node in a (possibly nested) nodes list."""
    for node in (nodes or []):
        if not isinstance(node, dict):
            continue
        yield node
        yield from iter_nodes(node.get("children"))


def node_matches_ref(node, ref):
    """True if node carries ``ref`` in ref/kind/testTag/nodeId (exact or
    prefix, since nodeId looks like 'dialpad_sip_audio_button/node[0]')."""
    for key in ("ref", "kind", "testTag", "nodeId"):
        v = node.get(key)
        if isinstance(v, str):
            if v == ref or v.startswith(ref + "/") or v.startswith(ref + "["):
                return True
    return False


def find_nodes_by_ref(nodes, ref):
    return [n for n in iter_nodes(nodes) if node_matches_ref(n, ref)]


def first_node_by_ref(nodes, ref):
    for n in iter_nodes(nodes):
        if node_matches_ref(n, ref):
            return n
    return None


def node_snippet(node, maxlen=160):
    """Short evidence snippet for a node."""
    parts = []
    for key in ("kind", "ref", "testTag"):
        v = node.get(key)
        if v:
            parts.append(f"{key}={v!r}")
    enabled = node.get("enabled")
    if enabled is not None:
        parts.append(f"enabled={enabled!r}")
    for field, v in node_text_fields(node):
        parts.append(f"{field}={v!r}")
    value = node.get("value")
    if value not in (None, ""):
        parts.append(f"value={value!r}")
    s = " ".join(parts)
    if len(s) > maxlen:
        s = s[: maxlen - 1] + "\u2026"
    return s


def unwrap_seen(data):
    """Top-level seenTree or ``result``-wrapped."""
    if isinstance(data, dict) and isinstance(data.get("result"), dict):
        return data["result"]
    if isinstance(data, dict):
        return data
    return None


def _strip_sip_prefix(selected_line_id):
    if isinstance(selected_line_id, str) and selected_line_id.lower().startswith("sip:"):
        return selected_line_id[4:]
    return selected_line_id


def _tokens_from_label(label):
    """Flexible label tokens: the label itself plus its alphanumeric parts."""
    if not label:
        return []
    toks = {label}
    for part in re.split(r"[^A-Za-z0-9]+", label):
        part = part.strip()
        if len(part) >= 2:
            toks.add(part)
    return [t for t in toks if t]


# ---------------------------------------------------------------------------
# Core check
# ---------------------------------------------------------------------------

def check(seen, case, selected_label=None):
    """Run all applicable assertions for ``case`` against ``seen`` (a dict).

    Returns a report dict with an ``exitCode`` field.
    """
    if not isinstance(seen, dict):
        return _error_report("seen is not a JSON object", case)

    accounts = seen.get("accounts") or []
    telemetry = seen.get("telemetry") or {}
    nodes = seen.get("nodes") or []
    dialog_stack = seen.get("dialogStack") or []
    call = seen.get("call") or {}

    selected_line_id = telemetry.get("selectedLineId")
    lines_count = telemetry.get("linesCount")

    # Selected account: match sip:<account id> or sim line id forms.
    sid = _strip_sip_prefix(selected_line_id)
    selected_account = None
    for acc in accounts:
        if isinstance(acc, dict) and acc.get("id") == sid:
            selected_account = acc
            break
    if selected_account is None and isinstance(sid, str):
        for acc in accounts:
            if isinstance(acc, dict) and acc.get("label") == sid:
                selected_account = acc
                break

    # Label: explicit CLI flag > selected account label > derived from id.
    label = selected_label
    if not label and isinstance(selected_account, dict):
        label = selected_account.get("label")
    if not label and isinstance(sid, str):
        label = sid
    tokens = _tokens_from_label(label)

    reg = None
    acc_enabled = None
    if isinstance(selected_account, dict):
        reg = selected_account.get("registration")
        acc_enabled = selected_account.get("enabled")

    buttons = [find_nodes_by_ref(nodes, ref) for ref in BUTTON_REFS]
    buttons = [b for b in buttons if b]  # present button groups (dedup not needed)
    present_buttons = []
    for group in buttons:
        present_buttons.extend(group)
    # De-duplicate by id while preserving order.
    seen_ids = set()
    uniq_buttons = []
    for b in present_buttons:
        nid = b.get("nodeId") or b.get("ref") or id(b)
        if nid in seen_ids:
            continue
        seen_ids.add(nid)
        uniq_buttons.append(b)
    present_buttons = uniq_buttons

    button = present_buttons[0] if present_buttons else None
    button_enabled = button.get("enabled") if button else None

    number_tf = find_nodes_by_ref(nodes, NUMBER_TEXTFIELD_REF)
    number_value = number_tf[0].get("value") if number_tf else None

    assertions = {}
    overall_pass = True

    def record(name, status, evidence, snippet=""):
        nonlocal overall_pass
        assertions[name] = {
            "status": status,
            "evidence": evidence,
            "snippet": snippet,
        }
        if status == "FAIL":
            overall_pass = False

    # ----------------------------- A1 -----------------------------
    if selected_account is not None:
        a1_evidence = (
            f'selectedLineId={selected_line_id!r} -> account id='
            f'{selected_account.get("id")!r} label={selected_account.get("label")!r} '
            f"registration={reg!r} enabled={acc_enabled!r}"
        )
        record("A1", "PASS", a1_evidence,
               node_snippet(selected_account) if isinstance(selected_account, dict) else "")
    else:
        record("A1", "FAIL",
               f"selectedLineId={selected_line_id!r} not found in accounts[] "
               f"(tried sip:<id> and sim/label id forms)",
               f"accounts={[a.get('id') for a in accounts if isinstance(a, dict)]}")

    # ----------------------------- A2 -----------------------------
    if case in ("offline-sip", "sim-selected"):
        reg_not_registered = (
            isinstance(reg, str) and reg.lower() != REGISTERED
        )
        button_ok = (
            button is not None and button_enabled is False
        )
        a2_ok = reg_not_registered and button_ok
        if a2_ok:
            a2_evidence = (
                f"registration={reg!r} (!=registered) and "
                f"{node_snippet(button)} enabled=false"
            )
            record("A2", "PASS", a2_evidence)
        else:
            parts = []
            if not reg_not_registered:
                parts.append(f"registration={reg!r} (expected !=registered)")
            if not button_ok:
                if button is None:
                    parts.append("no dialpad SIP call button node present")
                else:
                    parts.append(
                        f"{node_snippet(button)} enabled={button_enabled!r} "
                        "(expected false)"
                    )
            record("A2", "FAIL", "; ".join(parts) or "A2 conditions not met")
    else:
        record("A2", "NA", f"{case}: A2 (grey button) not applicable")

    # ----------------------------- A3 -----------------------------
    if case in ("offline-sip", "sim-selected"):
        reason_nodes = []  # (node, field, value)
        for n in iter_nodes(nodes):
            for field, v in node_text_fields(n):
                if REASON_RE.search(v):
                    reason_nodes.append((n, field, v))
                    break

        label_match = False
        matched_reason = None
        for n, field, v in reason_nodes:
            nv = normalize(v).lower()
            if label and label.lower() in nv:
                label_match = True
                matched_reason = (n, field, v)
                break
            for tok in tokens:
                if tok.lower() in nv:
                    label_match = True
                    matched_reason = (n, field, v)
                    break
            if label_match:
                break

        wording_only = bool(reason_nodes) and not label_match

        if label_match:
            n, field, v = matched_reason
            record("A3", "PASS",
                   f'reason node {field}={v!r} matches reason family and '
                   f"contains label/token {label!r}",
                   node_snippet(n))
        elif wording_only:
            n, field, v = reason_nodes[0]
            record("A3", "FAIL",
                   f'reason wording present ({node_snippet(n)[:90]!r}) but no '
                   f"label/token {label!r} -> REASON_WORDING_ONLY",
                   node_snippet(n))
            assertions["A3"]["sub"] = "REASON_WORDING_ONLY"
        else:
            record("A3", "FAIL",
                   f"no node text/contentDescription/stateDescription matches "
                   f"reason family {REASON_RE.pattern!r} containing label {label!r}",
                   f"nodes scanned: {sum(1 for _ in iter_nodes(nodes))}")
    else:
        record("A3", "NA", f"{case}: A3 (reason visible) not applicable")

    # ----------------------------- A4 -----------------------------
    if case in ("offline-sip", "sim-selected"):
        button_cdsd = ""
        if button is not None:
            for field, v in node_text_fields(button):
                button_cdsd += " " + v
        reason_node_cdsd = ""
        for n, field, v in (reason_nodes if case in ("offline-sip", "sim-selected") else []):
            for f2, v2 in node_text_fields(n):
                reason_node_cdsd += " " + v2

        button_carrier = bool(button is not None and REASON_RE.search(button_cdsd))
        reason_carrier = bool(REASON_RE.search(reason_node_cdsd))
        a4_ok = button_carrier or reason_carrier
        if a4_ok:
            carriers = []
            if button_carrier:
                carriers.append("button")
            if reason_carrier:
                carriers.append("reason-node")
            record("A4", "PASS",
                   f"TalkBack carrier(s): {', '.join(carriers)} "
                   f"(contentDescription/stateDescription carries reason wording)",
                   f"button cd/sd={button_cdsd.strip()!r} "
                   f"reason-node cd/sd={reason_node_cdsd.strip()!r}")
        else:
            record("A4", "FAIL",
                   "neither the call button node nor any reason node carries "
                   "contentDescription/stateDescription with the reason wording",
                   f"button cd/sd={button_cdsd.strip()!r} "
                   f"reason-node cd/sd={reason_node_cdsd.strip()!r}")
    else:
        record("A4", "NA", f"{case}: A4 (TalkBack reason) not applicable")

    # ----------------------------- A5 -----------------------------
    unexpected = [d for d in dialog_stack if d not in ALLOWED_DIALOGS]
    if not unexpected:
        record("A5", "PASS",
               f"dialogStack={dialog_stack}; no unexpected modals "
               f"(allowed: {sorted(ALLOWED_DIALOGS)})")
    else:
        record("A5", "FAIL",
               f"dialogStack contains unexpected/strict-routing dialogs: "
               f"{unexpected} (allowed: {sorted(ALLOWED_DIALOGS)})",
               f"dialogStack={dialog_stack}")

    # ----------------------------- A6 -----------------------------
    if case == "online":
        reg_registered = isinstance(reg, str) and reg.lower() == REGISTERED
        button_on = button is not None and button_enabled is True
        value_ok = (number_value is None) or (isinstance(number_value, str) and number_value != "")
        a6_ok = reg_registered and button_on and value_ok
        if a6_ok:
            record("A6", "PASS",
                   f"registration={reg!r} (registered), "
                   f"{node_snippet(button) if button else 'no button'} "
                   f"enabled=true, dialpad_number_textfield value={number_value!r}")
        else:
            parts = []
            if not reg_registered:
                parts.append(f"registration={reg!r} (expected registered)")
            if not button_on:
                if button is None:
                    parts.append("no dialpad SIP call button node present")
                else:
                    parts.append(
                        f"{node_snippet(button)} enabled={button_enabled!r} "
                        "(expected true)"
                    )
            if not value_ok:
                parts.append(
                    f"dialpad_number_textfield value={number_value!r} "
                    "(expected non-empty after typing)"
                )
            record("A6", "FAIL", "; ".join(parts) or "A6 conditions not met")
    else:
        record("A6", "NA", f"{case}: A6 (online typed) not applicable")

    applicable = [a for a in assertions.values() if a["status"] != "NA"]
    all_pass = all(a["status"] == "PASS" for a in applicable)

    report = {
        "case": case,
        "selectedLineId": selected_line_id,
        "linesCount": lines_count,
        "label": label,
        "selectedAccount": {
            "id": selected_account.get("id") if isinstance(selected_account, dict) else None,
            "label": selected_account.get("label") if isinstance(selected_account, dict) else None,
            "registration": reg,
            "enabled": acc_enabled,
        } if selected_account is not None else None,
        "assertions": assertions,
        "sub": {},
        "overall": "PASS" if all_pass else "FAIL",
        "exitCode": 0 if all_pass else 1,
    }
    # pull sub-flags up for easy reporting
    for name, a in assertions.items():
        if "sub" in a:
            report["sub"][name] = a.pop("sub")
    return report


def _error_report(msg, case):
    return {
        "case": case,
        "error": msg,
        "assertions": {},
        "overall": "FAIL",
        "exitCode": 1,
    }


def human_line(name, status, evidence, snippet=""):
    tag = f"{name} {status}"
    line = f"{tag}: {evidence}"
    if snippet:
        line += f" | {snippet}"
    return line


def print_human(report):
    for name in ("A1", "A2", "A3", "A4", "A5", "A6"):
        a = report.get("assertions", {}).get(name)
        if not a:
            continue
        line = human_line(name, a["status"], a["evidence"], a.get("snippet", ""))
        sub = report.get("sub", {}).get(name)
        if sub:
            line += f" [{sub}]"
        print(line)
    print(f"OVERALL {report['overall']} -> exit {report['exitCode']}")


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Parity #750 checker: judge a captured wire `seen` JSON "
        "against the grey+reason requirements."
    )
    parser.add_argument("seen_json", help="Path to the captured seen JSON file")
    parser.add_argument("--case", required=True, choices=CASES,
                        help="Which parity case to judge")
    parser.add_argument("--selected-label", default=None,
                        help="Override the selected line label used for "
                        "reason matching")
    parser.add_argument("--json", action="store_true",
                        help="Emit a compact JSON report to stdout instead of "
                        "human lines")
    args = parser.parse_args(argv)

    try:
        with open(args.seen_json, "r", encoding="utf-8") as f:
            raw = f.read()
    except FileNotFoundError:
        _fail(f"file not found: {args.seen_json}")
    except OSError as exc:
        _fail(f"cannot read {args.seen_json}: {exc}")

    try:
        data = json.loads(raw)
    except json.JSONDecodeError as exc:
        _fail(f"malformed JSON in {args.seen_json}: {exc}")

    seen = unwrap_seen(data)
    if seen is None:
        _fail(f"no seenTree found in {args.seen_json} (expected top-level or "
              f"'result'-wrapped object)")

    report = check(seen, args.case, selected_label=args.selected_label)

    if args.json:
        print(json.dumps(report, separators=(",", ":"), ensure_ascii=False))
    else:
        print_human(report)

    sys.exit(report["exitCode"])


if __name__ == "__main__":
    main()
