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
    parity750_check.py SEEN_JSON --case offline-sip|sim-selected|online|relay-offline|relay-online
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

Relay assertions (#752; recorded as B0-B3, only for the relay cases):
    B0  precondition. A relay-required candidate account is auto-detected
        from accounts[] (see _detect_relay_candidate: explicit
        useEmbeddedTailscale=true first, then alternative explicit key
        names, then transport/path string hints only when no explicit key
        is present on that account). relay-offline additionally requires
        telemetry.pathProfile.embeddedTailscaleEnabled is False and the
        candidate registration != registered; relay-online requires the
        embedded flag is True and registration == registered. If no
        candidate is found B0 FAILs with a diagnostic listing the
        account keys actually present.
    B1  (relay-offline) some node text/contentDescription/stateDescription
        matches /built[- ]in tailscale.*offline|turn on.*tailscale|
        tailscale.*off/i. (relay-online: NA -- no reason required.)
    B2  (relay-offline) an ACTIONABLE node (clickable, role=button, a
        'tap' availableAction, or a ref/kind/testTag containing 'button';
        and enabled is not False) whose own text/contentDescription -- or,
        failing that, a descendant's -- matches /turn on.*tailscale/i.
        Its ref/testTag/nodeId are reported (report["relay"]["turnOnAction"])
        for the act step. (relay-online, inverted) PASS iff no such
        enabled actionable turn-on node exists; a present one is a stale
        action and FAILs.
    B3  (relay-offline) TalkBack carrier: the actionable turn-on node or
        a B1 reason node carries the B1/turn-on wording in its own
        contentDescription/stateDescription. (relay-online: NA.)

For the relay cases A1 passes if either the selectedLineId account or a
relay candidate was found (the relay case auto-detects from accounts[]);
A2/A3/A4/A6 are NA and A5 (no unexpected modal) still applies.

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

CASES = ("offline-sip", "sim-selected", "online", "relay-offline", "relay-online")

RELAY_CASES = ("relay-offline", "relay-online")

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

# --- #752 relay wording ---------------------------------------------------
# Spec regexes: B1 /built-in tailscale.*offline|turn on.*tailscale|
# tailscale.*off/i and B2 /turn on.*tailscale/i. The hyphen in "built-in"
# is widened to [- ] so "built in Tailscale is offline" also matches.
RELAY_REASON_RE = re.compile(
    r"built[- ]in tailscale.*offline|turn on.*tailscale|tailscale.*off",
    re.IGNORECASE,
)
TURN_ON_RE = re.compile(r"turn on.*tailscale", re.IGNORECASE)

# Explicit per-account relay-required keys, in priority order. The wire
# field seen in the #750 captures is useEmbeddedTailscale; the rest hedge
# alternative names uiapi might choose (see FINDINGS unsure items).
EXPLICIT_RELAY_KEYS = (
    "useEmbeddedTailscale",
    "useBuiltInTailscale",
    "use_built_in_tailscale",
    "useBuiltinTailscale",
    "builtInTailscaleRequired",
    "embeddedTailscaleRequired",
    "requiresEmbeddedTailscale",
    "requiresTailscale",
    "tailscaleRequired",
    "requireTailscale",
    "embeddedTailscale",
)

# Transport/path hints, consulted only for an account carrying NO explicit
# relay key. Covers a tailscale/tsnet transport or server, a built-in /
# embedded-relay path marker, the word relay, or a Tailscale CGNAT
# (100.64.0.0/10) address. Baseline accounts (transport=TLS, engine=NONE)
# match none of these.
_RELAY_HINT_RE = re.compile(
    r"tailscale|tsnet|built[- ]in|embedded[-_ ]?relay|\brelay\b|"
    r"100\.(?:6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.\d{1,3}\.\d{1,3}",
    re.IGNORECASE,
)
# Account fields never used as hints (a label merely mentioning relay must
# not conjure a relay requirement).
_HINT_EXCLUDED_KEYS = {"id", "label"}

# Embedded-tailscale enabled flag: primary telemetry.pathProfile key from
# the spec/captures, then hedged alternatives at the same levels.
_EMBEDDED_ENABLED_KEYS = (
    "embeddedTailscaleEnabled",
    "embeddedEnabled",
    "tailscaleEnabled",
    "useEmbeddedTailscale",
)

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
# Relay (#752) detection helpers
# ---------------------------------------------------------------------------

def _first_hint_match(value, path=""):
    """First (path, string) under ``value`` matching the relay hint regex."""
    if isinstance(value, str):
        if _RELAY_HINT_RE.search(value):
            return (path, value)
        return None
    if isinstance(value, dict):
        for k, v in value.items():
            hit = _first_hint_match(v, f"{path}.{k}" if path else str(k))
            if hit:
                return hit
        return None
    if isinstance(value, (list, tuple)):
        for i, v in enumerate(value):
            hit = _first_hint_match(v, f"{path}[{i}]")
            if hit:
                return hit
    return None


def _detect_relay_candidate(accounts, selected_account):
    """Auto-detect a relay-required account from accounts[] (#752).

    Rule, per account, in order:
      1. Explicit: the first key from EXPLICIT_RELAY_KEYS present on the
         account is authoritative. True -> relay-required; False (or a
         non-bool) -> not relay-required, whatever any hint says.
      2. Hint fallback (no explicit key on that account): any string value
         (excluding id/label) matching _RELAY_HINT_RE -> relay-required.
    The candidate is the selected account if it qualifies, else the first
    qualifying account in accounts[] order (candidateIsSelected then
    reports False). Returns a diagnostics dict; ``account`` is None when
    nothing qualifies.
    """
    accounts = [a for a in (accounts or []) if isinstance(a, dict)]
    account_keys = sorted({k for a in accounts for k in a.keys()})
    explicit_keys_present = sorted(
        {k for a in accounts for k in EXPLICIT_RELAY_KEYS if k in a}
    )
    relay_accounts = []  # (account, rule, evidence)
    for acc in accounts:
        explicit_key = next((k for k in EXPLICIT_RELAY_KEYS if k in acc), None)
        if explicit_key is not None:
            if acc.get(explicit_key) is True:
                relay_accounts.append(
                    (acc, f"explicit:{explicit_key}=true",
                     f"{explicit_key}=True"))
            continue
        for field, value in acc.items():
            if field in _HINT_EXCLUDED_KEYS:
                continue
            hit = _first_hint_match(value, str(field))
            if hit:
                relay_accounts.append(
                    (acc, f"hint:{hit[0]}={hit[1]!r}",
                     f"transport/path hint {hit[0]}={hit[1]!r} "
                     f"(no explicit relay key on account)"))
                break

    chosen = None
    if relay_accounts:
        chosen = relay_accounts[0]
        for acc, rule, evidence in relay_accounts:
            if acc is selected_account or (
                selected_account is not None
                and acc.get("id") is not None
                and acc.get("id") == selected_account.get("id")
            ):
                chosen = (acc, rule, evidence)
                break

    candidate = chosen[0] if chosen else None
    is_selected = bool(
        candidate is not None
        and selected_account is not None
        and (candidate is selected_account
             or (candidate.get("id") is not None
                 and candidate.get("id") == selected_account.get("id")))
    )
    return {
        "account": candidate,
        "rule": chosen[1] if chosen else "",
        "evidence": chosen[2] if chosen else "",
        "candidateIsSelected": is_selected,
        "accountKeys": account_keys,
        "explicitKeysPresent": explicit_keys_present,
        "relayAccountIds": [a.get("id") for a, _, _ in relay_accounts],
    }


def _embedded_tailscale_info(telemetry):
    """Locate the embedded-tailscale enabled flag (bool) in telemetry.

    Primary: telemetry.pathProfile.embeddedTailscaleEnabled (spec and the
    #750 captures). Falls back to hedged key names at pathProfile level,
    then telemetry level. Non-bool values do not count as found but the
    first present key/value is kept for diagnostics.
    """
    telemetry = telemetry if isinstance(telemetry, dict) else {}
    path_profile = telemetry.get("pathProfile")
    if not isinstance(path_profile, dict):
        path_profile = {}
    found = None
    present = None  # (source, key, raw value) of first present key
    for source_name, source in (("telemetry.pathProfile", path_profile),
                                ("telemetry", telemetry)):
        for key in _EMBEDDED_ENABLED_KEYS:
            if key in source:
                if present is None:
                    present = (source_name, key, source[key])
                if isinstance(source[key], bool):
                    found = (source_name, key, source[key])
                    break
        if found is not None:
            break
    return {
        "enabled": found[2] if found else None,
        "source": found[0] if found else (present[0] if present else None),
        "key": found[1] if found else (present[1] if present else None),
        "rawPresent": present,
        "state": path_profile.get("embeddedTailscaleState"),
        "pathProfile": path_profile,
        "pathProfileKeys": sorted(path_profile.keys()),
        "telemetryKeys": sorted(telemetry.keys()),
    }


def _relay_context(accounts, telemetry, selected_account):
    ctx = _detect_relay_candidate(accounts, selected_account)
    ctx.update(_embedded_tailscale_info(telemetry))
    return ctx


def _is_actionable(node):
    """True if a wire node looks tappable: clickable, role=button, a 'tap'
    availableAction, or a ref/kind/testTag containing 'button'."""
    if not isinstance(node, dict):
        return False
    if node.get("clickable") is True:
        return True
    if str(node.get("role") or "").strip().lower() == "button":
        return True
    actions = node.get("availableActions")
    if isinstance(actions, (list, tuple)) and "tap" in actions:
        return True
    for key in ("ref", "kind", "testTag"):
        v = node.get(key)
        # Path forms ('dialpad_x_button/node[0]') are descendants of a
        # button, not the button itself; don't count them actionable.
        if isinstance(v, str) and "button" in v.lower() and "/" not in v and "[" not in v:
            return True
    return False


def _walk_with_depth(nodes, depth=0):
    for node in (nodes or []):
        if not isinstance(node, dict):
            continue
        yield node, depth
        yield from _walk_with_depth(node.get("children"), depth + 1)


def _find_turn_on_actions(nodes):
    """Find actionable 'turn on ... tailscale' nodes.

    Returns (enabled_actions, disabled_actions); each entry is a dict with
    actionNode/matchedNode/field/value/own/depth. An action node's own
    text/contentDescription is preferred; if that does not match, a
    descendant's text/contentDescription counts (own=False), keeping the
    actionable ancestor as the reported ref. Entries whose action node
    has enabled == False land in disabled_actions (not actionable).
    """
    enabled_actions = []
    disabled_actions = []
    for node, depth in _walk_with_depth(nodes):
        if not _is_actionable(node):
            continue
        entry = None
        for field in ("text", "contentDescription"):
            v = node.get(field)
            if isinstance(v, str) and TURN_ON_RE.search(normalize(v)):
                entry = {"actionNode": node, "matchedNode": node,
                         "field": field, "value": v, "own": True,
                         "depth": depth}
                break
        if entry is None:
            for desc in iter_nodes(node.get("children")):
                for field in ("text", "contentDescription"):
                    v = desc.get(field)
                    if isinstance(v, str) and TURN_ON_RE.search(normalize(v)):
                        entry = {"actionNode": node, "matchedNode": desc,
                                 "field": field, "value": v, "own": False,
                                 "depth": depth}
                        break
                if entry is not None:
                    break
        if entry is not None:
            if node.get("enabled") is False:
                disabled_actions.append(entry)
            else:
                enabled_actions.append(entry)
    # Own-field matches first; within each class the deepest action node
    # first, so the innermost actionable ancestor is reported.
    enabled_actions.sort(key=lambda e: (0 if e["own"] else 1, -e["depth"]))
    disabled_actions.sort(key=lambda e: (0 if e["own"] else 1, -e["depth"]))
    return enabled_actions, disabled_actions


def _find_relay_reason_nodes(nodes):
    """[(node, field, value)] whose text/cd/sd matches RELAY_REASON_RE."""
    out = []
    for n in iter_nodes(nodes):
        for field, v in node_text_fields(n):
            if RELAY_REASON_RE.search(normalize(v)):
                out.append((n, field, v))
                break
    return out


def _node_ref_info(node):
    if not isinstance(node, dict):
        return None
    return {
        "ref": node.get("ref"),
        "testTag": node.get("testTag"),
        "nodeId": node.get("nodeId"),
        "kind": node.get("kind"),
        "role": node.get("role"),
        "clickable": node.get("clickable"),
        "enabled": node.get("enabled"),
    }


def _cd_sd_matches(node, regex):
    """True if node's own contentDescription/stateDescription matches."""
    if not isinstance(node, dict):
        return False
    for field in ("contentDescription", "stateDescription"):
        v = node.get(field)
        if isinstance(v, str) and regex.search(normalize(v)):
            return True
    return False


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

    relay_ctx = None
    if case in RELAY_CASES:
        relay_ctx = _relay_context(accounts, telemetry, selected_account)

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
    elif relay_ctx is not None and relay_ctx.get("account") is not None:
        cand = relay_ctx["account"]
        record("A1", "PASS",
               f"selectedLineId={selected_line_id!r} not resolved to an "
               f"account, but relay candidate found in accounts[]: id="
               f'{cand.get("id")!r} label={cand.get("label")!r} '
               f"registration={cand.get('registration')!r} "
               f"(detection: {relay_ctx['rule']})",
               f"accounts={[a.get('id') for a in accounts if isinstance(a, dict)]}")
    else:
        a1_extra = ""
        if relay_ctx is not None:
            a1_extra = (
                f"; relay candidate: none (explicit relay keys present: "
                f"{relay_ctx['explicitKeysPresent']}; available account "
                f"keys: {relay_ctx['accountKeys']})"
            )
        record("A1", "FAIL",
               f"selectedLineId={selected_line_id!r} not found in accounts[] "
               f"(tried sip:<id> and sim/label id forms){a1_extra}",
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
    reason_nodes = []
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

    # ----------------------------- B0-B3 (relay) -----------------------------
    relay_report = None
    if case in RELAY_CASES:
        candidate = relay_ctx["account"]
        cand_reg = candidate.get("registration") if isinstance(candidate, dict) else None
        embedded = relay_ctx["enabled"]
        embedded_where = (
            f"{relay_ctx['source']}.{relay_ctx['key']}" if relay_ctx["key"] else None
        )
        is_offline = case == "relay-offline"
        expected_embedded = False if is_offline else True
        embedded_ok = embedded is expected_embedded
        if is_offline:
            reg_ok = isinstance(cand_reg, str) and cand_reg.lower() != REGISTERED
            reg_expect = "!=registered"
        else:
            reg_ok = isinstance(cand_reg, str) and cand_reg.lower() == REGISTERED
            reg_expect = "registered"

        # B0 precondition (candidate + embedded flag + registration).
        b0_parts = []
        if candidate is not None:
            b0_parts.append(
                f"relay candidate id={candidate.get('id')!r} "
                f"label={candidate.get('label')!r} "
                f"registration={cand_reg!r} (detection: {relay_ctx['rule']}; "
                f"candidateIsSelected={relay_ctx['candidateIsSelected']}, "
                f"selectedLineId={selected_line_id!r})"
            )
        else:
            if relay_ctx["explicitKeysPresent"]:
                b0_parts.append(
                    f"no relay-required candidate: explicit relay key(s) "
                    f"{relay_ctx['explicitKeysPresent']} present in "
                    f"accounts[] but no account has value true"
                )
            else:
                b0_parts.append(
                    "no relay-required candidate: no explicit relay key "
                    "(tried: " + ", ".join(EXPLICIT_RELAY_KEYS) + ") and no "
                    "transport/path hint (tailscale|tsnet|built-in|relay|"
                    "100.64/10) on any account"
                )
            b0_parts.append(
                f"available account keys: {relay_ctx['accountKeys']}"
            )
        if embedded_ok:
            b0_parts.append(
                f"{embedded_where}={embedded!r} "
                f"(expected {expected_embedded!r}; "
                f"embeddedTailscaleState={relay_ctx['state']!r})"
            )
        else:
            if relay_ctx["rawPresent"] is not None and embedded is None:
                src, k, raw = relay_ctx["rawPresent"]
                b0_parts.append(
                    f"{src}.{k}={raw!r} is not a bool "
                    f"(expected {expected_embedded!r})"
                )
            else:
                b0_parts.append(
                    f"{embedded_where}={embedded!r} "
                    f"(expected {expected_embedded!r}; "
                    f"embeddedTailscaleState={relay_ctx['state']!r})"
                )
            b0_parts.append(
                f"telemetry.pathProfile keys: {relay_ctx['pathProfileKeys']}; "
                f"telemetry keys: {relay_ctx['telemetryKeys']}"
            )
        if candidate is not None and not reg_ok:
            b0_parts.append(
                f"candidate registration={cand_reg!r} (expected {reg_expect})"
            )
        record("B0", "PASS" if (candidate is not None and embedded_ok and reg_ok) else "FAIL",
               "; ".join(b0_parts))

        # Node searches (run regardless of B0, for diagnostics).
        relay_reason_nodes = _find_relay_reason_nodes(nodes)
        enabled_actions, disabled_actions = _find_turn_on_actions(nodes)
        turn_on = enabled_actions[0] if enabled_actions else None

        # B1 reason wording.
        if is_offline:
            if relay_reason_nodes:
                rn, rfield, rvalue = relay_reason_nodes[0]
                record("B1", "PASS",
                       f"reason node {rfield}={rvalue!r} matches "
                       f"{RELAY_REASON_RE.pattern!r}",
                       node_snippet(rn))
            else:
                record("B1", "FAIL",
                       f"no node text/contentDescription/stateDescription "
                       f"matches relay reason {RELAY_REASON_RE.pattern!r} "
                       f"(nodes scanned: {sum(1 for _ in iter_nodes(nodes))})")
        else:
            record("B1", "NA", "relay-online: B1 (reason required) not applicable")

        # B2 actionable turn-on (inverted for relay-online).
        def _action_evidence(entry):
            an = entry["actionNode"]
            return (
                f"actionable node ref={an.get('ref')!r} "
                f"testTag={an.get('testTag')!r} nodeId={an.get('nodeId')!r} "
                f"kind={an.get('kind')!r} role={an.get('role')!r} "
                f"clickable={an.get('clickable')!r} "
                f"enabled={an.get('enabled')!r} matched "
                f"{entry['field']}={entry['value']!r} "
                f"(own={'yes' if entry['own'] else 'descendant'})"
            )

        if is_offline:
            if turn_on is not None:
                record("B2", "PASS",
                       "one-tap fix present: " + _action_evidence(turn_on),
                       node_snippet(turn_on["actionNode"]))
            else:
                ev = (
                    f"no ACTIONABLE node with text/contentDescription "
                    f"matching {TURN_ON_RE.pattern!r} "
                    f"(actionable = clickable/role=button/'tap' action/"
                    f"'button' ref, enabled is not False)"
                )
                if disabled_actions:
                    ev += ("; disabled turn-on node(s) present but not "
                           "actionable: " + _action_evidence(disabled_actions[0]))
                record("B2", "FAIL", ev)
        else:
            if enabled_actions:
                record("B2", "FAIL",
                       "actionable turn-on node present (relay-online "
                       "requires its absence; stale action if already on): "
                       + _action_evidence(enabled_actions[0]),
                       node_snippet(enabled_actions[0]["actionNode"]))
            else:
                ev = ("no actionable turn-on node present "
                      "(relay-online requires its absence)")
                if disabled_actions:
                    ev += ("; disabled turn-on node(s) present but not "
                           "actionable: " + _action_evidence(disabled_actions[0]))
                record("B2", "PASS", ev)

        # B3 TalkBack carrier.
        if is_offline:
            carriers = []
            _action_ids = {id(e["actionNode"]) for e in enabled_actions}
            if any(_cd_sd_matches(n, RELAY_REASON_RE)
                   for n, _f, _v in relay_reason_nodes
                   if id(n) not in _action_ids):
                carriers.append("reason-node")
            if any(_cd_sd_matches(e["actionNode"], TURN_ON_RE)
                   or _cd_sd_matches(e["actionNode"], RELAY_REASON_RE)
                   for e in enabled_actions):
                carriers.append("actionable-node")
            if carriers:
                record("B3", "PASS",
                       f"TalkBack carrier(s): {', '.join(carriers)} "
                       f"(contentDescription/stateDescription carries the "
                       f"relay wording)")
            else:
                record("B3", "FAIL",
                       "neither the actionable turn-on node nor any reason "
                       "node carries the relay wording in "
                       "contentDescription/stateDescription")
        else:
            record("B3", "NA", "relay-online: B3 (TalkBack reason) not applicable")

        reason_info = None
        if relay_reason_nodes:
            rn, rfield, rvalue = relay_reason_nodes[0]
            reason_info = _node_ref_info(rn)
            reason_info.update({"matchedField": rfield, "matchedValue": rvalue})
        action_info = None
        primary_action = turn_on if turn_on is not None else (
            enabled_actions[0] if enabled_actions else None)
        if primary_action is not None:
            an = primary_action["actionNode"]
            action_info = _node_ref_info(an)
            action_info.update({
                "matchedField": primary_action["field"],
                "matchedValue": primary_action["value"],
                "own": primary_action["own"],
                "text": an.get("text"),
                "contentDescription": an.get("contentDescription"),
                "stateDescription": an.get("stateDescription"),
            })
        relay_report = {
            "candidateAccountId": candidate.get("id") if isinstance(candidate, dict) else None,
            "candidateLabel": candidate.get("label") if isinstance(candidate, dict) else None,
            "candidateRegistration": cand_reg,
            "candidateIsSelected": relay_ctx["candidateIsSelected"],
            "detectionRule": relay_ctx["rule"] or None,
            "detectionEvidence": relay_ctx["evidence"] or None,
            "explicitRelayKeysPresent": relay_ctx["explicitKeysPresent"],
            "availableAccountKeys": relay_ctx["accountKeys"],
            "relayAccountIds": relay_ctx["relayAccountIds"],
            "embeddedTailscaleEnabled": embedded,
            "embeddedTailscaleEnabledKey": embedded_where,
            "embeddedTailscaleState": relay_ctx["state"],
            "pathProfileKeys": relay_ctx["pathProfileKeys"],
            "telemetryKeys": relay_ctx["telemetryKeys"],
            "reasonNode": reason_info,
            "turnOnAction": action_info,
            "disabledTurnOnAction": (
                _node_ref_info(disabled_actions[0]["actionNode"]) if disabled_actions else None
            ),
        }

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
    if relay_report is not None:
        report["relay"] = relay_report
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
    for name in ("A1", "A2", "A3", "A4", "A5", "A6", "B0", "B1", "B2", "B3"):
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
