"""Conformance cases for the FINAL background-mode schema draft.

Schema under test: api-schema.background.json
($id evensteven-remote-api/489-slice-a+background-v2, wire v=1).
Labeled examples/negatives: examples.json. Base wire schema: api-schema.base.json.

Stdlib only: json, re, sys (no pip, no jsonschema required).
A small draft-2020-12 subset validator is implemented below for the
keywords the draft actually uses: $ref (local), type, const, enum,
required, properties, additionalProperties, items, allOf, anyOf,
oneOf, not, if/then/else, minItems/maxItems, minimum/maximum,
minLength/maxLength, pattern, format=uuid (basic).
Annotations (description, default, title, $comment, examples) are ignored.

Run:  python3 test_background_conformance.py
Prints PASS/FAIL per case id, exits non-zero if any case FAILs.

One test function per case id, named test_<caseid>_<slug>.  The runner
executes test_* functions in definition order.

Cases whose expected verdict is INVALID but which the schema (as drafted)
accepts FAIL on purpose: they are draft findings, listed in FINDINGS.md
and conformance_cases.md (F-ids).  Two rule families are, by the draft's
own text, beyond single-instance JSON Schema and are therefore checked
as explicit instance (harness) checks in the test body, clearly marked
HARNESS in the case table: (a) interruptionPolicy.mapping positional
order ("JSON Schema cannot enforce per-position equality; conformance
MUST check it" - #/definitions/interruptionPolicy/properties/mapping),
and (b) progress-event sequence rules across events of one operationId
(at most one terminal, seq non-regression - a runtime rule).
"""
import contextlib
import io
import json
import re
import sys
import unittest

_DIR = __file__.rsplit("/", 1)[0] if "/" in __file__ else ""


def _path(name):
    return (_DIR + "/" + name) if _DIR else name


def _load(name):
    with open(_path(name), "r", encoding="utf-8") as fh:
        return json.load(fh)


SCHEMA = _load("../docs/remote-api/api-schema.background.json")
BASE_SCHEMA = _load("../docs/remote-api/api-schema.json")
EXAMPLES = _load("../docs/remote-api/background-examples.json")
_DEFS = SCHEMA["definitions"]

# ---------------------------------------------------------------- validator

_UUID_RE = re.compile(
    r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-"
    r"[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")


def _is_int(x):
    return isinstance(x, int) and not isinstance(x, bool)


def _is_num(x):
    return (isinstance(x, int) and not isinstance(x, bool)) or isinstance(x, float)


def _type_ok(inst, t):
    if t == "integer":
        return _is_int(inst) or (isinstance(inst, float) and float(inst).is_integer())
    if t == "number":
        return _is_num(inst)
    if t == "string":
        return isinstance(inst, str)
    if t == "boolean":
        return isinstance(inst, bool)
    if t == "object":
        return isinstance(inst, dict)
    if t == "array":
        return isinstance(inst, list)
    if t == "null":
        return inst is None
    return True


def _json_equal(a, b):
    if isinstance(a, bool) or isinstance(b, bool):
        return isinstance(a, bool) and isinstance(b, bool) and a == b
    if _is_num(a) and _is_num(b):
        return a == b
    if type(a) is not type(b):
        return False
    if isinstance(a, list):
        return len(a) == len(b) and all(_json_equal(x, y) for x, y in zip(a, b))
    if isinstance(a, dict):
        return set(a) == set(b) and all(_json_equal(a[k], b[k]) for k in a)
    return a == b


def _resolve(ptr):
    if ptr == "#":
        return SCHEMA
    if not ptr.startswith("#/"):
        raise AssertionError("unsupported ref: " + str(ptr))
    cur = SCHEMA
    for raw in ptr[2:].split("/"):
        part = raw.replace("~1", "/").replace("~0", "~")
        cur = cur[part]
    return cur


def _sub_valid(inst, schema):
    errs = []
    _validate(inst, schema, "$", errs)
    return len(errs) == 0


def _validate(inst, schema, path, errs):
    if schema is True:
        return
    if schema is False:
        errs.append(path + ": false schema rejects every instance")
        return
    if not isinstance(schema, dict):
        return
    if "$ref" in schema:
        _validate(inst, _resolve(schema["$ref"]), path, errs)
    if "type" in schema:
        types = schema["type"] if isinstance(schema["type"], list) else [schema["type"]]
        if not any(_type_ok(inst, t) for t in types):
            errs.append("%s: %r is not of type(s) %s" % (path, inst, types))
    if "const" in schema and not _json_equal(inst, schema["const"]):
        errs.append("%s: %r != const %r" % (path, inst, schema["const"]))
    if "enum" in schema and not any(_json_equal(inst, v) for v in schema["enum"]):
        errs.append("%s: %r not in enum" % (path, inst))
    if _is_num(inst):
        if "minimum" in schema and inst < schema["minimum"]:
            errs.append("%s: %r < minimum %r" % (path, inst, schema["minimum"]))
        if "maximum" in schema and inst > schema["maximum"]:
            errs.append("%s: %r > maximum %r" % (path, inst, schema["maximum"]))
        if "exclusiveMinimum" in schema and inst <= schema["exclusiveMinimum"]:
            errs.append("%s: %r <= exclusiveMinimum %r" % (path, inst, schema["exclusiveMinimum"]))
        if "exclusiveMaximum" in schema and inst >= schema["exclusiveMaximum"]:
            errs.append("%s: %r >= exclusiveMaximum %r" % (path, inst, schema["exclusiveMaximum"]))
    if isinstance(inst, str):
        if "pattern" in schema and not re.search(schema["pattern"], inst):
            errs.append("%s: %r does not match pattern %r" % (path, inst, schema["pattern"]))
        if schema.get("format") == "uuid" and not _UUID_RE.match(inst):
            errs.append("%s: %r is not a basic uuid" % (path, inst))
        if "minLength" in schema and len(inst) < schema["minLength"]:
            errs.append("%s: string shorter than minLength" % path)
        if "maxLength" in schema and len(inst) > schema["maxLength"]:
            errs.append("%s: string longer than maxLength" % path)
    if isinstance(inst, list):
        if "minItems" in schema and len(inst) < schema["minItems"]:
            errs.append("%s: %d items < minItems %d" % (path, len(inst), schema["minItems"]))
        if "maxItems" in schema and len(inst) > schema["maxItems"]:
            errs.append("%s: %d items > maxItems %d" % (path, len(inst), schema["maxItems"]))
        items = schema.get("items")
        if isinstance(items, (dict, bool)):
            for i, item in enumerate(inst):
                _validate(item, items, "%s[%d]" % (path, i), errs)
    if isinstance(inst, dict):
        for req in schema.get("required", []):
            if req not in inst:
                errs.append("%s: missing required %r" % (path, req))
        props = schema.get("properties") or {}
        for key, val in inst.items():
            if key in props:
                _validate(val, props[key], path + "." + key, errs)
        if "additionalProperties" in schema:
            ap = schema["additionalProperties"]
            for key in inst:
                if key not in props:
                    if ap is False:
                        errs.append("%s: additional property %r not allowed" % (path, key))
                    elif isinstance(ap, dict):
                        _validate(inst[key], ap, path + "." + key, errs)
    if "allOf" in schema:
        for sub in schema["allOf"]:
            _validate(inst, sub, path, errs)
    if "anyOf" in schema:
        if not any(_sub_valid(inst, sub) for sub in schema["anyOf"]):
            errs.append(path + ": matches no anyOf branch")
    if "oneOf" in schema:
        n = sum(1 for sub in schema["oneOf"] if _sub_valid(inst, sub))
        if n != 1:
            errs.append("%s: matches %d oneOf branches, expected 1" % (path, n))
    if "not" in schema and _sub_valid(inst, schema["not"]):
        errs.append(path + ": matches forbidden 'not' schema")
    if "if" in schema:
        if _sub_valid(inst, schema["if"]):
            if "then" in schema:
                _validate(inst, schema["then"], path, errs)
        elif "else" in schema:
            _validate(inst, schema["else"], path, errs)


def _errors(inst, pointer):
    errs = []
    _validate(inst, _resolve(pointer), "$", errs)
    return errs


def _ok(inst, pointer):
    return len(_errors(inst, pointer)) == 0


def assert_valid(inst, pointer, label=""):
    errs = _errors(inst, pointer)
    if errs:
        raise AssertionError("expected VALID %s vs %s, got: %s"
                             % (label, pointer, "; ".join(errs[:4])))


def assert_invalid(inst, pointer, label=""):
    errs = _errors(inst, pointer)
    if not errs:
        raise AssertionError("expected INVALID %s vs %s, but schema ACCEPTED it"
                             % (label, pointer))


def _copy(x):
    return json.loads(json.dumps(x))


def _ptr(name):
    return "#/definitions/" + name


# ---------------------------------------------------------------- constants

RID = "3f6a1c2e-7b4d-4e8f-9a1b-2c3d4e5f6a7b"
OPID = "9a8b7c6d-5e4f-4321-8765-432109876543"
PID1 = "11111111-1111-4111-8111-111111111111"
PID2 = "22222222-2222-4222-8222-222222222222"
TS = 1766000000000
PRECEDENCE = ["mode-off", "real-call", "user-foreground", "mic-taken",
              "camera-taken", "low-battery", "thermal", "metered-network",
              "doze", "other"]
EX = "-invalid-"


def _rep(by="real-call", resumable=True):
    return {"state": "interrupted", "interruptedBy": by,
            "resourcesReleased": True, "timestampMs": TS + 200,
            "timestampMono": 1200, "resumable": resumable,
            "detail": "incoming call paused the test",
            "action": "action.call_place", "requestId": RID,
            "operationId": OPID}


def _entry(at_mono=1200, by="real-call"):
    return {"at": TS + 200, "atMono": at_mono, "by": by,
            "freed": ["mic", "telephony"], "resumed_at": None}


def _segment(seg_id="seg-1", outcome="interrupted", by="real-call"):
    return {"segmentId": seg_id, "startedAt": TS, "endedAt": TS + 200,
            "startedAtMono": 1000, "endedAtMono": 1200, "outcome": outcome,
            "stepsFrom": 0, "stepsTo": 2, "checkpoint": "dialed",
            "interruptedBy": by, "evidenceSeqFrom": 1, "evidenceSeqTo": 2}


def _prog_running(seq=1, pid=PID1):
    return {"progressId": pid, "seq": seq, "operationId": OPID,
            "requestId": RID, "action": "action.call_place",
            "state": "running", "phase": "running", "terminal": False,
            "updatedAtMs": TS + 100, "percent": 40, "step": 2,
            "totalSteps": 5, "message": "dialing test line"}


def _prog_interrupted(seq=2, pid=PID2):
    return {"progressId": pid, "seq": seq, "operationId": OPID,
            "requestId": RID, "action": "action.call_place",
            "state": "interrupted", "phase": "interrupted", "terminal": True,
            "updatedAtMs": TS + 200, "percent": 100, "step": 5,
            "totalSteps": 5, "interruptedBy": "real-call",
            "interruption": _rep()}


def _prog_failed():
    return {"progressId": PID2, "seq": 3, "operationId": OPID,
            "requestId": RID, "action": "action.call_place",
            "state": "ended", "phase": "failed", "terminal": True,
            "updatedAtMs": TS + 300, "percent": 60,
            "error": {"code": "INTERNAL", "message": "real bug",
                      "retryable": False},
            "interruptedBy": None}


def _prog_completed():
    return {"progressId": PID2, "seq": 2, "operationId": OPID,
            "requestId": RID, "action": "action.call_place",
            "state": "ended", "phase": "completed", "terminal": True,
            "updatedAtMs": TS + 200, "percent": 100, "step": 5,
            "totalSteps": 5}


def _bgtest_full():
    return {"state": "interrupted", "outcome": "interrupted",
            "sessionMode": "background", "runId": "run-1",
            "testId": "test-1", "resume": "auto", "operationId": OPID,
            "resumeToken": None, "interruptedBy": "real-call",
            "interruption": _rep(), "resourcesHeld": [],
            "resourcesReleased": True, "resumable": True,
            "startedAtMs": TS, "updatedAtMs": TS + 200,
            "startedAtMono": 900, "updatedAtMono": 1200,
            "progress": {"stepsDone": 2, "stepsTotal": 5,
                         "lastCheckpoint": "dialed", "segment": "seg-1"},
            "interruptions": [_entry()],
            "segments": [_segment()],
            "provenBeforeInterruption": [
                {"check": "call_state_active", "result": "queued", "atMs": TS}],
            "provenAfterResume": [],
            "progressEvents": [_prog_running(), _prog_interrupted()],
            "progressEventsLatest": _prog_interrupted()}


def _bgtest_running():
    return {"state": "running", "operationId": OPID, "resumeToken": None,
            "interruptedBy": None, "interruption": None,
            "resourcesHeld": [], "resourcesReleased": True,
            "resumable": False, "startedAtMs": TS, "updatedAtMs": TS + 100,
            "terminationReason": None,
            "progress": {"stepsDone": 2, "stepsTotal": 5,
                         "lastCheckpoint": "dialed", "segment": "seg-1"},
            "progressEventsLatest": _prog_running(),
            "progressEvents": [_prog_running()]}


def _wire_off():
    return {"listener": "not_running",
            "requestToBackgroundDoor": "no_response_connection_refused_or_timeout",
            "ifPresentedToBaseListener": "NOT_ENABLED", "mutation": "none",
            "standInActive": False, "detailedTelemetry": False,
            "measurableCost": "no_additional_cost_beyond_base_listener"}


def _mode_on():
    return {"state": "on", "visibleIndicator": True,
            "sessionsTerminatedOnOff": True,
            "activatedBy": "person-at-phone",
            "pairedKeyId": "owner-key-2026-12", "autoOffSeconds": 1800,
            "autoOffAtMs": TS + 1800000, "indicatorKind": "status_bar"}


def _mode_off():
    return {"state": "off", "visibleIndicator": False,
            "sessionsTerminatedOnOff": True,
            "activatedBy": "person-at-phone", "pairedKeyId": None,
            "autoOffSeconds": None, "autoOffAtMs": None,
            "wireWhenOff": _wire_off()}


def _mapping_entry(by):
    if by == "mode-off":
        return {"interruptedBy": by, "sessionEffect": "ended",
                "resumable": False, "terminal": True,
                "actionEffect": "interrupted", "resumePolicy": "none"}
    if by == "user-foreground":
        return {"interruptedBy": by, "sessionEffect": "interrupted",
                "resumable": True, "terminal": False,
                "actionEffect": "interrupted", "resumePolicy": "manual"}
    return {"interruptedBy": by, "sessionEffect": "interrupted",
            "resumable": True, "terminal": False,
            "actionEffect": "interrupted", "resumePolicy": "auto"}


def _policy():
    return {"precedence": list(PRECEDENCE),
            "mapping": [_mapping_entry(b) for b in PRECEDENCE],
            "coalescing": True,
            "reentrancy": "coalesced_no_reentry_resources_freed_once",
            "resumePolicyPerCause": True}


def _lifecycle():
    edges = [("running", "pausing", "interrupt"),
             ("pausing", "interrupted", "pause-complete"),
             ("interrupted", "resuming", "resume-ok"),
             ("resuming", "running", "resume-complete"),
             ("interrupted", "ended", "resume-impossible"),
             ("running", "ended", "cancel"),
             ("pausing", "ended", "cancel"),
             ("interrupted", "ended", "cancel"),
             ("resuming", "ended", "cancel"),
             ("running", "ended", "mode-off"),
             ("pausing", "ended", "mode-off"),
             ("interrupted", "ended", "mode-off"),
             ("resuming", "ended", "genuine-bug")]
    return {"states": ["running", "pausing", "interrupted", "resuming", "ended"],
            "initial": "running", "terminal": ["ended"],
            "resumableCauses": PRECEDENCE[1:], "nonResumableCauses": ["mode-off"],
            "transitions": [{"from": a, "to": b, "trigger": t} for a, b, t in edges],
            "resumePolicyPerCause": True}


def _req_entry(window=False, mic=False, camera=False, speaker=False,
               focus=False, bg=True, line=False, phys="none"):
    return {"needsWindow": window, "needsMic": mic, "needsCamera": camera,
            "needsSpeaker": speaker, "needsFocus": focus,
            "backgroundCapable": bg, "lineAffecting": line,
            "physicalDeviceUse": phys}


def _overrides():
    ov = {
        "mic_tone": _req_entry(mic=True, line=True, phys="existing-engine-port"),
        "mic_file": _req_entry(mic=True, line=True, phys="existing-engine-port"),
        "speaker_measure": _req_entry(speaker=True, line=True,
                                      phys="existing-engine-port"),
        "camera_synthetic": _req_entry(camera=True, line=True,
                                       phys="existing-engine-port")}
    ov["camera_synthetic"]["foregroundFgsPrecondition"] = True
    return ov


def _media(kind):
    if kind == "mic_tone":
        return {"kind": kind, "port": "mic-injection",
                "source": {"toneHz": 440, "durationMs": 1000,
                           "fileRef": None, "pattern": None},
                "engine": "auto", "measure": None}
    if kind == "mic_file":
        return {"kind": kind, "port": "mic-injection",
                "source": {"toneHz": None, "durationMs": 1000,
                           "fileRef": "test-tone.wav", "pattern": None},
                "engine": "auto", "measure": None}
    if kind == "camera_synthetic":
        return {"kind": kind, "port": "camera-injection",
                "source": {"toneHz": None, "durationMs": 1000,
                           "fileRef": None, "pattern": "color-bars"},
                "engine": "auto", "measure": None}
    return {"kind": kind, "port": "audio-measurement", "source": None,
            "engine": "auto",
            "measure": {"durationMs": 500, "metrics": ["rms", "peak"]}}


def _constraints():
    return {"oneApp": True, "oneCore": True, "oneBuild": True,
            "noSecondListener": True, "noBuildConfigDebug": True,
            "standInsOnExistingEnginePortsOnly": True,
            "modeNeverChangesCallLineTextUnlessStandIn": True,
            "testLineIsolationRequired": True, "resumePolicyPerCause": True}


def _emergency():
    return {"appliesTo": "background call origination, including "
            "contact/account/number resolution to a dial target",
            "evaluatedBeforeDispatch": True, "neverDial": True,
            "code": "EMERGENCY_NUMBER_BLOCKED", "noTestCall": True}


def _controller():
    return {"singleActiveController": True,
            "takeover": "none_by_default_explicit_session_stop_from_active_controller",
            "secondControllerCode": "CONTROLLER_CONFLICT",
            "identitySource": "transport_derived_never_client_supplied",
            "sessionStopRequired": True}


def _idempotency():
    return {"exactRetry": "cached_original_response",
            "sameIdDifferentPayload": "refused_idempotency_conflict_never_executed",
            "interruptedBeforeDispatch": "cached_interrupted_result",
            "retryRequiresNewRequestId": True, "progressNotInLedger": True,
            "progressReadsSideEffectFree": True}


def _seen_tree(bgtest=None):
    tree = {"v": 1, "revision": "rev-1", "screen": "main", "tab": None,
            "dialogStack": [], "nodes": [{"ref": "root", "role": "Application"}],
            "call": {"state": "idle"},
            "accounts": [{"id": "test-line-001", "label": "test line",
                          "engine": "baresip", "registration": "registered"}]}
    if bgtest is not None:
        tree["backgroundTest"] = bgtest
    return tree


def _mapping_position_ok(policy):
    prec = policy.get("precedence") or []
    mapping = policy.get("mapping") or []
    return (len(mapping) == len(prec)
            and all(m.get("interruptedBy") == prec[i]
                    for i, m in enumerate(mapping)))


def _progress_sequence_ok(events):
    seqs = [e.get("seq") for e in events]
    if any(not _is_int(s) for s in seqs):
        return False
    if seqs != sorted(seqs) or len(set(seqs)) != len(seqs):
        return False
    pids = [e.get("progressId") for e in events]
    if len(set(pids)) != len(pids):
        return False
    terms = [i for i, e in enumerate(events) if e.get("terminal") is True]
    if len(terms) > 1:
        return False
    if terms and terms[0] != len(events) - 1:
        return False
    return True


# ---------------------------------------------------------------- EX: labeled valid examples (examples.json)

def test_ex01_background_request():
    assert_valid(_copy(EXAMPLES["examples"]["background_request"]),
                 EXAMPLES["targets"]["background_request"], "background_request")


def test_ex02_valid_response():
    assert_valid(_copy(EXAMPLES["examples"]["valid_response"]),
                 EXAMPLES["targets"]["valid_response"], "valid_response")


def test_ex03_interrupted_report():
    assert_valid(_copy(EXAMPLES["examples"]["interrupted_report"]),
                 EXAMPLES["targets"]["interrupted_report"], "interrupted_report")


def test_ex04_interrupted_progress_event():
    assert_valid(_copy(EXAMPLES["examples"]["interrupted_progress_event"]),
                 EXAMPLES["targets"]["interrupted_progress_event"],
                 "interrupted_progress_event")


def test_ex05_mode_off_refusal():
    inst = _copy(EXAMPLES["examples"]["mode_off_refusal"])
    assert_valid(inst, EXAMPLES["targets"]["mode_off_refusal"], "mode_off_refusal")
    err = inst["error"]
    if not (err["code"] == "NOT_ENABLED" and err["retryable"] is False):
        raise AssertionError("mode-off refusal must be NOT_ENABLED retryable=false")


def test_ex06_mode_on_session_status():
    assert_valid(_copy(EXAMPLES["examples"]["mode_on_session_status"]),
                 EXAMPLES["targets"]["mode_on_session_status"])


def test_ex07_mode_off_session_status():
    assert_valid(_copy(EXAMPLES["examples"]["mode_off_session_status"]),
                 EXAMPLES["targets"]["mode_off_session_status"])


def test_ex08_action_requirements_matrix():
    inst = _copy(EXAMPLES["examples"]["action_requirements_matrix"])
    assert_valid(inst, EXAMPLES["targets"]["action_requirements_matrix"])
    if set(inst) != set(_DEFS["actionName"]["enum"]) or len(inst) != 20:
        raise AssertionError("matrix keys must be exactly the 20 actionNames")


# ---------------------------------------------------------------- PX: labeled payloads vs their specific payload_targets

def _payload(name):
    return _copy(EXAMPLES["examples"]["background_action_payloads"][name])


def test_px01_call_place_specific():
    assert_valid(_payload("call_place"),
                 EXAMPLES["payload_targets"]["call_place"])


def test_px02_call_answer_specific():
    assert_valid(_payload("call_answer"),
                 EXAMPLES["payload_targets"]["call_answer"])


def test_px03_camera_switch_specific():
    assert_valid(_payload("camera_switch"),
                 EXAMPLES["payload_targets"]["camera_switch"])


def test_px04_text_send_specific():
    assert_valid(_payload("text_send"),
                 EXAMPLES["payload_targets"]["text_send"])


def test_px05_setting_set_specific():
    assert_valid(_payload("setting_set"),
                 EXAMPLES["payload_targets"]["setting_set"])


def test_px06_state_read_specific():
    assert_valid(_payload("state_read"),
                 EXAMPLES["payload_targets"]["state_read"])


def test_px07_media_inject_specific():
    assert_valid(_payload("media_inject"),
                 EXAMPLES["payload_targets"]["media_inject"])


def test_px08_session_pause_specific():
    assert_valid(_payload("session_pause"),
                 EXAMPLES["payload_targets"]["session_pause"])


def test_px09_session_resume_specific():
    assert_valid(_payload("session_resume"),
                 EXAMPLES["payload_targets"]["session_resume"])


# ---------------------------------------------------------------- AP: labeled payloads vs actionPayload (declared top target)
# F1/F2 findings: see FINDINGS.md. AP02/AP05/AP09 are expected to FAIL
# against the draft as written (labeled valid, draft rejects).

def test_ap01_call_place_action_payload():
    assert_valid(_payload("call_place"), _ptr("actionPayload"))


def test_ap02_call_answer_action_payload():
    assert_valid(_payload("call_answer"), _ptr("actionPayload"))


def test_ap03_camera_switch_action_payload():
    assert_valid(_payload("camera_switch"), _ptr("actionPayload"))


def test_ap04_text_send_action_payload():
    assert_valid(_payload("text_send"), _ptr("actionPayload"))


def test_ap05_setting_set_action_payload():
    assert_valid(_payload("setting_set"), _ptr("actionPayload"))


def test_ap06_state_read_action_payload():
    assert_valid(_payload("state_read"), _ptr("actionPayload"))


def test_ap07_media_inject_action_payload():
    assert_valid(_payload("media_inject"), _ptr("actionPayload"))


def test_ap08_session_pause_action_payload():
    assert_valid(_payload("session_pause"), _ptr("actionPayload"))


def test_ap09_session_resume_action_payload():
    assert_valid(_payload("session_resume"), _ptr("actionPayload"))


# ---------------------------------------------------------------- NG: labeled negatives (examples.json)

def _neg(name):
    neg = EXAMPLES["negative_examples"][name]
    if neg["must_be_valid"] is not False:
        raise AssertionError("labeled negative %s must_be_valid must be false" % name)
    return _copy(neg["instance"]), neg["target"]


def test_ng01_call_place_missing_testlineid():
    inst, tgt = _neg("call_place_missing_testLineId")
    assert_invalid(inst, tgt)


def test_ng02_action_payload_with_mode():
    inst, tgt = _neg("action_payload_with_mode")
    assert_invalid(inst, tgt)


def test_ng03_action_payload_with_needs():
    inst, tgt = _neg("action_payload_with_needs")
    assert_invalid(inst, tgt)


def test_ng04_media_inject_wrong_port():
    inst, tgt = _neg("media_inject_wrong_port")
    assert_invalid(inst, tgt)


def test_ng05_session_resume_without_token():
    inst, tgt = _neg("session_resume_without_token")
    assert_invalid(inst, tgt)


def test_ng06_interrupted_progress_missing_report():
    inst, tgt = _neg("interrupted_progress_missing_report")
    assert_invalid(inst, tgt)


# ---------------------------------------------------------------- ND: every NEW definition, one valid + one invalid (35 defs)

def test_nd01_action_requirement_entry_valid():
    assert_valid(_req_entry(mic=True, line=True, phys="existing-engine-port"),
                 _ptr("actionRequirementEntry"))


def test_nd02_action_requirement_entry_invalid():
    bad = _req_entry(mic=True, line=True, phys="existing-engine-port")
    del bad["needsMic"]
    assert_invalid(bad, _ptr("actionRequirementEntry"), "missing needsMic")
    bad2 = _req_entry(mic=True, line=True, phys="existing-engine-port")
    bad2["debugOnly"] = True
    assert_invalid(bad2, _ptr("actionRequirementEntry"), "extra debugOnly")
    bad3 = _req_entry(mic=True, line=True, phys="debug-build")
    assert_invalid(bad3, _ptr("actionRequirementEntry"), "build phys value")


def test_nd03_action_requirements_valid():
    assert_valid({"needsWindow": False, "needsMic": True, "needsCamera": False,
                  "needsSpeaker": False, "needsFocus": False},
                 _ptr("actionRequirements"))


def test_nd04_action_requirements_invalid():
    assert_invalid({"needsWindow": False, "needsMic": True, "needsCamera": False,
                    "needsSpeaker": False, "needsFocus": False,
                    "needsTelephony": True},
                   _ptr("actionRequirements"), "extra needsTelephony")
    assert_invalid({"needsWindow": False, "needsMic": True, "needsCamera": False,
                    "needsSpeaker": False},
                   _ptr("actionRequirements"), "missing needsFocus")


def test_nd05_action_requirements_matrix_valid():
    assert_valid(_copy(EXAMPLES["examples"]["action_requirements_matrix"]),
                 _ptr("actionRequirementsMatrix"))


def test_nd06_action_requirements_matrix_invalid():
    inst = _copy(EXAMPLES["examples"]["action_requirements_matrix"])
    inst["action.tap"]["needsWindow"] = False
    assert_invalid(inst, _ptr("actionRequirementsMatrix"), "tap needsWindow const flip")


def test_nd07_background_constraints_valid():
    assert_valid(_constraints(), _ptr("backgroundConstraints"))


def test_nd08_background_constraints_invalid():
    bad = _constraints()
    bad["oneApp"] = False
    assert_invalid(bad, _ptr("backgroundConstraints"), "oneApp false")
    bad2 = _constraints()
    bad2["debugOnlyGating"] = True
    assert_invalid(bad2, _ptr("backgroundConstraints"), "extra field")


def test_nd09_background_test_valid():
    assert_valid(_bgtest_full(), _ptr("backgroundTest"), "full E shape interrupted")
    assert_valid(_bgtest_running(), _ptr("backgroundTest"), "running")


def test_nd10_background_test_invalid():
    bad = _bgtest_full()
    del bad["interruption"]
    assert_invalid(bad, _ptr("backgroundTest"), "interrupted without interruption")
    bad2 = _bgtest_full()
    bad2["state"] = "paused"
    assert_invalid(bad2, _ptr("backgroundTest"), "old state word paused")


def test_nd11_call_control_payload_valid():
    assert_valid({"op": "call_answer", "testLineId": "tl-1", "callId": None,
                  "value": None}, _ptr("callControlPayload"))
    assert_valid({"op": "call_hold", "testLineId": "tl-1", "callId": "c1",
                  "value": True}, _ptr("callControlPayload"))


def test_nd12_call_control_payload_invalid():
    assert_invalid({"op": "call_answer", "callId": None},
                   _ptr("callControlPayload"), "missing testLineId")
    assert_invalid({"op": "call_place", "testLineId": "tl-1"},
                   _ptr("callControlPayload"), "op not in enum")


def test_nd13_call_place_payload_valid():
    assert_valid({"op": "call_place", "number": "+15550100",
                  "testLineId": "tl-1", "engine": "auto", "video": False},
                 _ptr("callPlacePayload"))


def test_nd14_call_place_payload_invalid():
    assert_invalid({"op": "call_place", "number": "+15550100",
                    "testLineId": "tl-1", "mode": "background"},
                   _ptr("callPlacePayload"), "extra mode field")
    assert_invalid({"op": "call_place", "testLineId": "tl-1"},
                   _ptr("callPlacePayload"), "missing number")


def test_nd15_camera_switch_payload_valid():
    assert_valid({"op": "camera_switch", "testLineId": "tl-1", "callId": "c1",
                  "camera": "toggle"}, _ptr("cameraSwitchPayload"))


def test_nd16_camera_switch_payload_invalid():
    assert_invalid({"op": "camera_switch", "callId": "c1", "camera": "toggle"},
                   _ptr("cameraSwitchPayload"), "missing testLineId")
    assert_invalid({"op": "camera_switch", "testLineId": "tl-1",
                    "camera": "selfie"}, _ptr("cameraSwitchPayload"),
                   "camera enum")


def test_nd17_capabilities_valid():
    assert_valid({"refreshPolicy": "per_response_re_read_on_refusal",
                  "backgroundModeSupported": True, "mediaInjectionSupported": True,
                  "progressSupported": True}, _ptr("capabilities"))


def test_nd18_capabilities_invalid():
    assert_invalid({"refreshPolicy": "per_response_re_read_on_refusal",
                    "debugBuild": True}, _ptr("capabilities"), "extra debugBuild")
    assert_invalid({"backgroundModeSupported": True},
                   _ptr("capabilities"), "missing refreshPolicy")
    assert_invalid({"refreshPolicy": "cache_forever"},
                   _ptr("capabilities"), "refreshPolicy const")


def test_nd19_controller_policy_valid():
    assert_valid(_controller(), _ptr("controllerPolicy"))


def test_nd20_controller_policy_invalid():
    bad = _controller()
    bad["takeover"] = "silent_takeover"
    assert_invalid(bad, _ptr("controllerPolicy"), "takeover const")
    bad2 = _controller()
    bad2["secondControllerCode"] = "NOT_ENABLED"
    assert_invalid(bad2, _ptr("controllerPolicy"), "secondControllerCode const")


def test_nd21_emergency_policy_valid():
    assert_valid(_emergency(), _ptr("emergencyPolicy"))


def test_nd22_emergency_policy_invalid():
    bad = _emergency()
    bad["neverDial"] = False
    assert_invalid(bad, _ptr("emergencyPolicy"), "neverDial const")
    bad2 = _emergency()
    bad2["code"] = "TEST_LINE_BLOCKED"
    assert_invalid(bad2, _ptr("emergencyPolicy"), "code const")


def test_nd23_idempotency_policy_valid():
    assert_valid(_idempotency(), _ptr("idempotencyPolicy"))


def test_nd24_idempotency_policy_invalid():
    bad = _idempotency()
    bad["exactRetry"] = "execute_again"
    assert_invalid(bad, _ptr("idempotencyPolicy"), "exactRetry const")
    bad2 = _idempotency()
    bad2["progressNotInLedger"] = False
    assert_invalid(bad2, _ptr("idempotencyPolicy"), "progressNotInLedger const")


def test_nd25_interrupted_by_valid():
    for val in PRECEDENCE:
        assert_valid(val, _ptr("interruptedBy"), "ten-enum %s" % val)


def test_nd26_interrupted_by_invalid():
    for val in ["user-call", "real_call", "media-taken-now", "paused",
                "DEBUG_ONLY", "", 1, None]:
        assert_invalid(val, _ptr("interruptedBy"), "hostile %r" % (val,))


def test_nd27_interruption_entry_valid():
    assert_valid(_entry(), _ptr("interruptionEntry"))
    e = _entry()
    e["resumed_at"] = TS + 5000
    e["resumedAtMono"] = 6200
    assert_valid(e, _ptr("interruptionEntry"), "resumed entry")


def test_nd28_interruption_entry_invalid():
    for drop in ["atMono", "resumed_at", "at", "by", "freed"]:
        bad = _entry()
        del bad[drop]
        assert_invalid(bad, _ptr("interruptionEntry"), "missing " + drop)
    bad = _entry()
    bad["by"] = "user-call"
    assert_invalid(bad, _ptr("interruptionEntry"), "old by value")


def test_nd29_interruption_mapping_valid():
    assert_valid(_mapping_entry("mode-off"), _ptr("interruptionMapping"))
    assert_valid(_mapping_entry("real-call"), _ptr("interruptionMapping"))
    assert_valid(_mapping_entry("user-foreground"), _ptr("interruptionMapping"))


def test_nd30_interruption_mapping_invalid():
    bad = _mapping_entry("mode-off")
    bad["resumePolicy"] = "auto"
    assert_invalid(bad, _ptr("interruptionMapping"), "mode-off resume auto")
    bad = _mapping_entry("mode-off")
    bad["resumable"] = True
    assert_invalid(bad, _ptr("interruptionMapping"), "mode-off resumable")
    bad = _mapping_entry("user-foreground")
    bad["resumePolicy"] = "auto"
    assert_invalid(bad, _ptr("interruptionMapping"), "user-foreground resume auto")
    bad = _mapping_entry("real-call")
    bad["actionEffect"] = "failed"
    assert_invalid(bad, _ptr("interruptionMapping"), "actionEffect failed")


def test_nd31_interruption_policy_valid():
    pol = _policy()
    assert_valid(pol, _ptr("interruptionPolicy"))
    if not _mapping_position_ok(pol):
        raise AssertionError("canonical mapping must be in precedence order")


def test_nd32_interruption_policy_invalid():
    bad = _policy()
    bad["precedence"] = list(reversed(PRECEDENCE))
    assert_invalid(bad, _ptr("interruptionPolicy"), "precedence reversed")
    bad2 = _policy()
    bad2["mapping"] = bad2["mapping"][:9]
    assert_invalid(bad2, _ptr("interruptionPolicy"), "mapping 9 items")
    bad3 = _policy()
    bad3["coalescing"] = False
    assert_invalid(bad3, _ptr("interruptionPolicy"), "coalescing const")


def test_nd33_interruption_report_valid():
    assert_valid(_rep("real-call", True), _ptr("interruptionReport"))
    assert_valid(_rep("mode-off", False), _ptr("interruptionReport"))


def test_nd34_interruption_report_invalid():
    assert_invalid(_rep("mode-off", True), _ptr("interruptionReport"),
                   "mode-off resumable true")
    bad = _rep()
    bad["resourcesReleased"] = False
    assert_invalid(bad, _ptr("interruptionReport"), "resourcesReleased const")
    bad = _rep()
    bad["state"] = "failed"
    assert_invalid(bad, _ptr("interruptionReport"), "state const interrupted")


def test_nd35_media_inject_payload_valid():
    assert_valid({"op": "media_inject", "testLineId": "tl-1", "callId": None,
                  "media": _media("mic_tone")}, _ptr("mediaInjectPayload"))


def test_nd36_media_inject_payload_invalid():
    assert_invalid({"op": "media_inject", "media": _media("mic_tone")},
                   _ptr("mediaInjectPayload"), "missing testLineId")
    assert_invalid({"op": "media_inject", "testLineId": "tl-1"},
                   _ptr("mediaInjectPayload"), "missing media")
    bad = {"op": "media_inject", "testLineId": "tl-1", "callId": None,
           "media": _media("mic_tone"), "debugOnly": True}
    assert_invalid(bad, _ptr("mediaInjectPayload"), "extra debugOnly")


def test_nd37_media_injection_valid():
    for kind in ["mic_tone", "mic_file", "camera_synthetic", "speaker_measure"]:
        assert_valid(_media(kind), _ptr("mediaInjection"), kind)


def test_nd38_media_injection_invalid():
    bad = _media("mic_tone")
    bad["port"] = "camera-injection"
    assert_invalid(bad, _ptr("mediaInjection"), "mic_tone wrong port")
    bad = _media("camera_synthetic")
    bad["port"] = "mic-injection"
    assert_invalid(bad, _ptr("mediaInjection"), "camera wrong port")
    bad = _media("speaker_measure")
    bad["port"] = "mic-injection"
    assert_invalid(bad, _ptr("mediaInjection"), "speaker_measure wrong port")
    bad = _media("mic_tone")
    bad["source"] = {"durationMs": 1000}
    assert_invalid(bad, _ptr("mediaInjection"), "mic_tone missing toneHz")
    bad = _media("speaker_measure")
    bad["measure"] = None
    assert_invalid(bad, _ptr("mediaInjection"), "speaker_measure missing measure")


def test_nd39_media_overrides_valid():
    assert_valid(_overrides(), _ptr("mediaInjectionCapabilityOverrides"))


def test_nd40_media_overrides_invalid():
    bad = _copy(_overrides())
    bad["mic_tone"]["needsMic"] = False
    assert_invalid(bad, _ptr("mediaInjectionCapabilityOverrides"), "mic_tone needsMic")
    bad = _copy(_overrides())
    del bad["camera_synthetic"]
    assert_invalid(bad, _ptr("mediaInjectionCapabilityOverrides"), "missing kind")
    bad = _copy(_overrides())
    bad["speaker_measure"]["physicalDeviceUse"] = "physical-device"
    assert_invalid(bad, _ptr("mediaInjectionCapabilityOverrides"), "phys const")


def test_nd41_media_injection_requirement_valid():
    assert_valid(_req_entry(speaker=True, line=True, phys="existing-engine-port"),
                 _ptr("mediaInjectionRequirement"))


def test_nd42_media_injection_requirement_invalid():
    bad = _req_entry(speaker=True, line=True, phys="existing-engine-port")
    del bad["needsSpeaker"]
    assert_invalid(bad, _ptr("mediaInjectionRequirement"), "missing needsSpeaker")
    bad = _req_entry(speaker=True, line=True, phys="existing-engine-port")
    bad["debugOnly"] = False
    assert_invalid(bad, _ptr("mediaInjectionRequirement"), "extra debugOnly")
    bad = _req_entry(speaker=True, line=True, phys="debug-build")
    assert_invalid(bad, _ptr("mediaInjectionRequirement"), "phys enum")


def test_nd43_mode_off_wire_behavior_valid():
    assert_valid(_wire_off(), _ptr("modeOffWireBehavior"))


def test_nd44_mode_off_wire_behavior_invalid():
    for key, val in [("listener", "running"),
                     ("requestToBackgroundDoor", "responds_ok"),
                     ("ifPresentedToBaseListener", "DEBUG_ONLY"),
                     ("mutation", "call_placed"), ("standInActive", True),
                     ("detailedTelemetry", True),
                     ("measurableCost", "some_cost")]:
        bad = _wire_off()
        bad[key] = val
        assert_invalid(bad, _ptr("modeOffWireBehavior"), "flip " + key)
    bad = _wire_off()
    bad["extra"] = 1
    assert_invalid(bad, _ptr("modeOffWireBehavior"), "extra field")


def test_nd45_mode_state_valid():
    assert_valid(_mode_on(), _ptr("modeState"), "on")
    assert_valid(_mode_off(), _ptr("modeState"), "off")


def test_nd46_mode_state_invalid():
    bad = _mode_on()
    bad["visibleIndicator"] = False
    assert_invalid(bad, _ptr("modeState"), "on invisible")
    bad = _mode_on()
    bad["activatedBy"] = "script"
    assert_invalid(bad, _ptr("modeState"), "activatedBy script")
    bad = _mode_off()
    del bad["wireWhenOff"]
    assert_invalid(bad, _ptr("modeState"), "off missing wireWhenOff")
    bad = _mode_off()
    bad["autoOffSeconds"] = 60
    assert_invalid(bad, _ptr("modeState"), "off autoOffSeconds non-null")


def test_nd47_progress_event_valid():
    assert_valid(_prog_running(), _ptr("progressEvent"), "running")
    assert_valid(_prog_completed(), _ptr("progressEvent"), "completed")
    assert_valid(_prog_failed(), _ptr("progressEvent"), "failed")
    assert_valid(_prog_interrupted(), _ptr("progressEvent"), "interrupted")


def test_nd48_progress_event_invalid():
    bad = _prog_running()
    bad["seq"] = 0
    assert_invalid(bad, _ptr("progressEvent"), "seq 0")
    bad = _prog_running()
    del bad["progressId"]
    assert_invalid(bad, _ptr("progressEvent"), "missing progressId")
    bad = _prog_running()
    bad["terminal"] = True
    assert_invalid(bad, _ptr("progressEvent"), "running terminal true")
    bad = _prog_failed()
    del bad["error"]
    assert_invalid(bad, _ptr("progressEvent"), "failed without error")


def test_nd49_proven_check_valid():
    for val in ["tone_injected", "audio_measured", "camera_frame_count",
                "call_state_active", "test_line_isolated"]:
        assert_valid(val, _ptr("provenCheck"), val)


def test_nd50_proven_check_invalid():
    for val in ["debug_tone", "raw_audio_dumped", "phone_number_read", 7, None]:
        assert_invalid(val, _ptr("provenCheck"), "hostile %r" % (val,))


def test_nd51_proven_entry_valid():
    assert_valid({"check": "tone_injected", "result": "ok", "atMs": TS},
                 _ptr("provenEntry"))


def test_nd52_proven_entry_invalid():
    assert_invalid({"check": "tone_injected", "result": "ok"},
                   _ptr("provenEntry"), "missing atMs")
    assert_invalid({"check": "debug_ok", "result": "ok", "atMs": TS},
                   _ptr("provenEntry"), "check enum")
    assert_invalid({"check": "tone_injected", "result": "ok", "atMs": TS,
                    "debugOnly": True}, _ptr("provenEntry"), "extra field")


def test_nd53_safe_text_valid():
    assert_valid("dialing test line", _ptr("safeText"))


def test_nd54_safe_text_invalid():
    for val in [42, None, True, {"text": "x"}, ["x"]]:
        assert_invalid(val, _ptr("safeText"), "non-string %r" % (val,))


def test_nd55_segment_entry_valid():
    assert_valid(_segment(), _ptr("segmentEntry"))
    assert_valid(_segment("seg-2", "completed", None), _ptr("segmentEntry"),
                 "completed segment")


def test_nd56_segment_entry_invalid():
    for drop in ["startedAtMono", "endedAtMono", "segmentId", "outcome",
                 "evidenceSeqFrom"]:
        bad = _segment()
        del bad[drop]
        assert_invalid(bad, _ptr("segmentEntry"), "missing " + drop)
    bad = _segment()
    bad["outcome"] = "failed"
    assert_invalid(bad, _ptr("segmentEntry"), "plain failed outcome")


def test_nd57_session_control_payload_valid():
    assert_valid({"op": "pause", "reason": None}, _ptr("sessionControlPayload"))
    assert_valid({"op": "resume", "reason": None, "resumeToken": "tok-1"},
                 _ptr("sessionControlPayload"))
    assert_valid({"op": "stop", "reason": None}, _ptr("sessionControlPayload"))
    assert_valid({"op": "status", "reason": None}, _ptr("sessionControlPayload"))


def test_nd58_session_control_payload_invalid():
    assert_invalid({"op": "resume"}, _ptr("sessionControlPayload"), "no token")
    assert_invalid({"op": "resume", "resumeToken": None},
                   _ptr("sessionControlPayload"), "null token")
    assert_invalid({"op": "pause", "mode": "background"},
                   _ptr("sessionControlPayload"), "extra mode")


def test_nd59_session_lifecycle_valid():
    assert_valid(_lifecycle(), _ptr("sessionLifecycle"))


def test_nd60_session_lifecycle_invalid():
    bad = _lifecycle()
    bad["transitions"] = bad["transitions"][:11]
    assert_invalid(bad, _ptr("sessionLifecycle"), "11 transitions")
    bad = _lifecycle()
    bad["states"] = bad["states"][:4]
    assert_invalid(bad, _ptr("sessionLifecycle"), "4 states")
    bad = _lifecycle()
    bad["resumableCauses"] = list(reversed(bad["resumableCauses"]))
    assert_invalid(bad, _ptr("sessionLifecycle"), "resumableCauses order const")
    bad = _lifecycle()
    bad["initial"] = "interrupted"
    assert_invalid(bad, _ptr("sessionLifecycle"), "initial const")


def test_nd61_session_state_valid():
    for val in ["running", "pausing", "interrupted", "resuming", "ended"]:
        assert_valid(val, _ptr("sessionState"), val)


def test_nd62_session_state_invalid():
    for val in ["paused", "failed", "idle", "started", ""]:
        assert_invalid(val, _ptr("sessionState"), "hostile %r" % (val,))


def test_nd63_setting_set_payload_valid():
    assert_valid({"op": "setting_set", "setting": "enable", "value": True,
                  "testLineId": "tl-1"}, _ptr("settingSetPayload"))
    assert_valid({"op": "setting_set", "setting": "codec-pref",
                  "value": "opus", "testLineId": "tl-1"},
                 _ptr("settingSetPayload"))


def test_nd64_setting_set_payload_invalid():
    assert_invalid({"op": "setting_set", "setting": "enable", "value": True},
                   _ptr("settingSetPayload"), "missing testLineId")
    assert_invalid({"op": "setting_set", "value": True, "testLineId": "tl-1"},
                   _ptr("settingSetPayload"), "missing setting")
    assert_invalid({"op": "setting_set", "setting": "enable",
                    "testLineId": "tl-1"}, _ptr("settingSetPayload"),
                   "missing value")


def test_nd65_state_read_payload_valid():
    assert_valid({"op": "state_read", "testLineId": "tl-1", "scope": "account",
                  "callId": None}, _ptr("stateReadPayload"))


def test_nd66_state_read_payload_invalid():
    assert_invalid({"op": "state_read", "scope": "account"},
                   _ptr("stateReadPayload"), "missing testLineId")
    assert_invalid({"op": "state_read", "testLineId": "tl-1",
                    "scope": "user-lines"}, _ptr("stateReadPayload"),
                   "scope enum")


def test_nd67_state_transition_valid():
    assert_valid({"from": "running", "to": "pausing", "trigger": "interrupt"},
                 _ptr("stateTransition"))


def test_nd68_state_transition_invalid():
    assert_invalid({"from": "paused", "to": "interrupted",
                    "trigger": "interrupt"}, _ptr("stateTransition"),
                   "from paused")
    assert_invalid({"from": "running", "trigger": "interrupt"},
                   _ptr("stateTransition"), "missing to")


def test_nd69_text_send_payload_valid():
    assert_valid({"op": "text_send", "to": "+15550199", "text": "test",
                  "testLineId": "tl-1"}, _ptr("textSendPayload"))


def test_nd70_text_send_payload_invalid():
    assert_invalid({"op": "text_send", "to": "+15550199", "text": "test"},
                   _ptr("textSendPayload"), "missing testLineId")
    assert_invalid({"op": "text_send", "to": "+15550199",
                    "testLineId": "tl-1"}, _ptr("textSendPayload"),
                   "missing text")
    assert_invalid({"op": "text_send", "text": "test", "testLineId": "tl-1"},
                   _ptr("textSendPayload"), "missing to")


# ---------------------------------------------------------------- OW: owner hard constraints, envelope, E-spec, gaps
# OW04, OW11 are expected to FAIL against the draft as written
# (by-design deviations; shim asserts exactly this set). OW35/OW43 were
# closed by hardening; OW47 was re-aimed by the P2-A resumeToken
# never-collected amendment (absent/null VALID, string INVALID).

def test_ow01_envelope_identical_to_base():
    for name in ["wireRequest", "wireResponse"]:
        if _DEFS[name] != BASE_SCHEMA["definitions"][name]:
            raise AssertionError("%s definition differs from base schema" % name)
    if SCHEMA["$id"] != "evensteven-remote-api/489-slice-a+background-v2":
        raise AssertionError("schema $id revision mismatch")
    for ptr in ["#/definitions/wireRequest/properties/v/const",
                "#/definitions/wireResponse/properties/v/const"]:
        if _resolve(ptr) != 1:
            raise AssertionError("wire v must be const 1 at " + ptr)


def test_ow02_envelope_extra_fields_and_v2():
    req = _copy(EXAMPLES["examples"]["background_request"])
    bad = _copy(req)
    bad["mode"] = "background"
    assert_invalid(bad, _ptr("wireRequest"), "wireRequest extra mode")
    bad = _copy(req)
    bad["backgroundTest"] = {}
    assert_invalid(bad, _ptr("wireRequest"), "wireRequest extra backgroundTest")
    resp = {"v": 1, "requestId": RID, "error": {"code": "INTERNAL",
            "message": "x", "progress": {}}}
    assert_invalid(resp, _ptr("wireResponse"), "wireResponse extra progress")
    for defname, inst in [
            ("wireRequest", dict(_copy(req), v=2)),
            ("wireResponse", {"v": 2, "requestId": RID,
                              "result": {"ok": True, "revision": "r"}}),
            ("seenTree", dict(_seen_tree(), v=2))]:
        assert_invalid(inst, _ptr(defname), defname + " v=2")


def test_ow03_wire_response_neither_result_nor_error():
    assert_invalid({"v": 1, "requestId": RID}, _ptr("wireResponse"))


def test_ow04_wire_response_both_result_and_error():
    inst = {"v": 1, "requestId": RID,
            "result": {"ok": True, "revision": "r", "status": "interrupted",
                       "interruptedBy": "real-call"},
            "error": {"code": "INTERRUPTED", "message": "interrupted",
                      "retryable": True}}
    assert_invalid(inst, _ptr("wireResponse"),
                   "interrupted result must carry no errorBody")


def test_ow05_unknown_action_request_invalid():
    req = _copy(EXAMPLES["examples"]["background_request"])
    for act in ["action.future_thing", "mode.on", "mode.off", "session.mode"]:
        bad = _copy(req)
        bad["action"] = act
        assert_invalid(bad, _ptr("wireRequest"), "unknown action " + act)


def test_ow06_unsupported_action_response_valid():
    assert_valid({"v": 1, "requestId": RID,
                  "error": {"code": "UNSUPPORTED_ACTION",
                            "message": "unsupported action",
                            "retryable": False}}, _ptr("wireResponse"))


def test_ow07_unknown_error_code_and_internal_fallback():
    assert_invalid({"code": "SOME_FUTURE_CODE", "message": "x"},
                   _ptr("errorBody"), "unknown future code")
    assert_valid({"code": "INTERNAL", "message": "category text",
                  "retryable": False}, _ptr("errorBody"),
                 "INTERNAL fallback code known to old clients")


def test_ow08_error_codes_base12_present_and_valid():
    base_codes = BASE_SCHEMA["definitions"]["errorBody"]["properties"]["code"]["enum"]
    bg_codes = _DEFS["errorBody"]["properties"]["code"]["enum"]
    if len(base_codes) != 12 or not set(base_codes) <= set(bg_codes):
        raise AssertionError("base 12 error codes must all be present")
    for code in base_codes:
        assert_valid({"code": code, "message": "category text",
                      "retryable": False}, _ptr("errorBody"), code)


def test_ow09_error_codes_debug_only_not_resumable_absent():
    bg_codes = _DEFS["errorBody"]["properties"]["code"]["enum"]
    for code in ["DEBUG_ONLY", "NOT_RESUMABLE"]:
        if code in bg_codes:
            raise AssertionError(code + " must NOT be in the error enum")
        assert_invalid({"code": code, "message": "x", "retryable": False},
                       _ptr("errorBody"), "code " + code)
    for code in ["RESUME_UNAVAILABLE", "INTERRUPTED", "CONTROLLER_CONFLICT",
                 "TEST_LINE_BLOCKED"]:
        if code not in bg_codes:
            raise AssertionError(code + " must be present in the error enum")


def test_ow10_interrupted_retryable_true_rule():
    assert_valid({"code": "INTERRUPTED", "message": "interrupted",
                  "retryable": True}, _ptr("errorBody"), "INTERRUPTED valid")
    assert_invalid({"code": "INTERRUPTED", "message": "x", "retryable": False},
                   _ptr("errorBody"), "INTERRUPTED retryable false")
    assert_invalid({"code": "INTERRUPTED", "message": "x"},
                   _ptr("errorBody"), "INTERRUPTED retryable missing")


def test_ow11_not_enabled_retryable_false_required():
    assert_invalid({"code": "NOT_ENABLED",
                    "message": "background mode is not enabled",
                    "retryable": True}, _ptr("errorBody"),
                   "NOT_ENABLED mode-off refusal retryable true")
    assert_invalid({"code": "NOT_ENABLED", "message": "x"},
                   _ptr("errorBody"), "NOT_ENABLED retryable missing")


def test_ow12_no_build_vocabulary_structural():
    props, enums, consts = set(), set(), set()

    def walk(node):
        if isinstance(node, dict):
            for k, v in node.items():
                if k in ("description", "$comment", "examples"):
                    continue
                if k == "properties" and isinstance(v, dict):
                    props.update(v.keys())
                if k == "enum" and isinstance(v, list):
                    enums.update(x for x in v if isinstance(x, str))
                if k == "const" and isinstance(v, str):
                    consts.add(v)
                walk(v)
        elif isinstance(node, list):
            for x in node:
                walk(x)

    walk(SCHEMA)
    for token in ["DEBUG_ONLY", "debugOnly", "releaseBehavior",
                  "BuildConfig.DEBUG", "debugBuild"]:
        if token in props or token in enums or token in consts:
            raise AssertionError("build-vocabulary token present structurally: " + token)
    # property/action names must not offer a mode switch action
    for act in ["mode.on", "mode.off", "session.mode_on"]:
        if act in _DEFS["actionName"]["enum"]:
            raise AssertionError("mode-switch action present: " + act)


def test_ow13_action_payload_gating_fields_rejected():
    base = {"op": "tap", "ref": "btn.ok"}
    assert_valid(base, _ptr("actionPayload"), "tap base")
    for field, val in [("mode", "background"), ("needs", ["mic"]),
                       ("needsMic", True), ("needsWindow", True),
                       ("needsCamera", False), ("debugOnly", True),
                       ("releaseBehavior", "behave"), ("debugBuild", True),
                       ("buildType", "release"), ("backgroundMode", True)]:
        bad = dict(base)
        bad[field] = val
        assert_invalid(bad, _ptr("actionPayload"), "gating field " + field)


def test_ow14_specific_payload_gating_fields_rejected():
    cases = [
        (dict(_payload("call_place"), mode="background"), "callPlacePayload"),
        (dict(_payload("text_send"), needsMic=True), "textSendPayload"),
        (dict(_payload("media_inject"), debugOnly=True), "mediaInjectPayload"),
        (dict(_payload("setting_set"), needsWindow=True), "settingSetPayload"),
        (dict(_payload("state_read"), mode="background"), "stateReadPayload"),
        (dict(_payload("camera_switch"), needs=["camera"]), "cameraSwitchPayload"),
    ]
    for inst, defname in cases:
        assert_invalid(inst, _ptr(defname), defname + " gating field")


def test_ow15_seen_get_payload_stays_closed():
    assert_valid({"scope": "screen", "sinceRevision": "rev-1"},
                 _ptr("seenGetPayload"), "base seen.get payload")
    assert_invalid({"scope": "screen", "mode": "background"},
                   _ptr("seenGetPayload"), "mode field")
    assert_invalid({"scope": "background"}, _ptr("seenGetPayload"),
                   "scope background")


def test_ow16_precedence_wrong_order_or_value():
    bad = _policy()
    bad["precedence"] = list(reversed(PRECEDENCE))
    assert_invalid(bad, _ptr("interruptionPolicy"), "precedence reversed")
    bad = _policy()
    bad["precedence"][2] = "user-call"
    assert_invalid(bad, _ptr("interruptionPolicy"), "old precedence value")
    bad = _policy()
    bad["precedence"] = PRECEDENCE + ["other"]
    assert_invalid(bad, _ptr("interruptionPolicy"), "precedence 11 items")


def test_ow17_mapping_wrong_count():
    bad = _policy()
    bad["mapping"] = bad["mapping"][:9]
    assert_invalid(bad, _ptr("interruptionPolicy"), "mapping 9")
    bad = _policy()
    bad["mapping"] = bad["mapping"] + [_mapping_entry("other")]
    assert_invalid(bad, _ptr("interruptionPolicy"), "mapping 11")


def test_ow18_mapping_positional_order_harness():
    # HARNESS check (draft: JSON Schema cannot enforce per-position
    # equality; conformance MUST check it). Schema alone ACCEPTS this.
    bad = _policy()
    bad["mapping"][0], bad["mapping"][1] = bad["mapping"][1], bad["mapping"][0]
    assert_valid(bad, _ptr("interruptionPolicy"),
                 "schema alone accepts swapped mapping (documented)")
    if _mapping_position_ok(bad):
        raise AssertionError("harness must reject swapped mapping order")


def test_ow19_action_result_interrupted_valid():
    inst = {"ok": True, "revision": "rev-1", "status": "interrupted",
            "interruptedBy": "real-call", "needs": ["telephony"]}
    assert_valid(inst, _ptr("actionResult"))
    if inst["ok"] is not True or "error" in inst or "errorBody" in inst:
        raise AssertionError("interrupted result: ok=true, no errorBody")


def test_ow20_action_result_invalid_variants():
    assert_invalid({"ok": True, "revision": "r", "status": "interrupted"},
                   _ptr("actionResult"), "interrupted without interruptedBy")
    assert_invalid({"ok": True, "revision": "r", "status": "interrupted",
                    "interruptedBy": None},
                   _ptr("actionResult"), "interruptedBy null")
    assert_invalid({"ok": False, "revision": "r"}, _ptr("actionResult"),
                   "ok false")
    assert_invalid({"ok": True, "revision": "r", "status": "failed"},
                   _ptr("actionResult"), "status failed")
    assert_invalid({"ok": True, "revision": "r", "status": "started"},
                   _ptr("actionResult"), "started without operationId")
    assert_invalid({"ok": True, "revision": "r", "status": "ok",
                    "interruptedBy": "real-call"}, _ptr("actionResult"),
                   "interruptedBy with status ok")
    assert_invalid({"ok": True, "revision": "r", "emergencyBlocked": True},
                   _ptr("actionResult"), "emergencyBlocked const false")


def test_ow21_needs_echo_enum():
    assert_valid({"ok": True, "revision": "r",
                  "needs": ["window", "mic", "telephony"]},
                 _ptr("actionResult"), "needs echo valid")
    for bad_needs in [["focus"], ["debug"], ["window", "user-call"], [1]]:
        assert_invalid({"ok": True, "revision": "r", "needs": bad_needs},
                       _ptr("actionResult"), "needs %r" % (bad_needs,))


def test_ow22_session_state_exactly_five():
    expected = {"running", "pausing", "interrupted", "resuming", "ended"}
    if set(_DEFS["sessionState"]["enum"]) != expected:
        raise AssertionError("sessionState enum must be exactly the E five")
    assert_invalid("paused", _ptr("sessionState"), "old word paused")


def test_ow23_matrix_missing_or_extra_key():
    inst = _copy(EXAMPLES["examples"]["action_requirements_matrix"])
    del inst["session.resume"]
    assert_invalid(inst, _ptr("actionRequirementsMatrix"), "missing key")
    inst = _copy(EXAMPLES["examples"]["action_requirements_matrix"])
    inst["mode.on"] = _copy(inst["seen.get"])
    assert_invalid(inst, _ptr("actionRequirementsMatrix"), "extra mode.on key")


def test_ow24_matrix_const_flips():
    flips = [("action.tap", "needsFocus", False),
             ("action.camera_switch", "physicalDeviceUse", "none"),
             ("action.media_inject", "lineAffecting", False),
             ("action.call_place", "backgroundCapable", False),
             ("seen.get", "backgroundCapable", False),
             ("action.media_inject", "physicalDeviceUse", "none"),
             ("action.camera_switch", "needsCamera", False)]
    for act, field, val in flips:
        inst = _copy(EXAMPLES["examples"]["action_requirements_matrix"])
        inst[act][field] = val
        assert_invalid(inst, _ptr("actionRequirementsMatrix"),
                       "%s %s flip" % (act, field))


def test_ow25_overrides_const_flips():
    flips = [("mic_file", "needsMic", False),
             ("camera_synthetic", "needsCamera", False),
             ("speaker_measure", "needsSpeaker", False),
             ("mic_tone", "physicalDeviceUse", "physical-device"),
             ("mic_tone", "backgroundCapable", False),
             ("speaker_measure", "lineAffecting", False)]
    for kind, field, val in flips:
        inst = _copy(_overrides())
        inst[kind][field] = val
        assert_invalid(inst, _ptr("mediaInjectionCapabilityOverrides"),
                       "%s %s flip" % (kind, field))


def test_ow26_per_kind_port_consts():
    good_ports = {"mic_tone": "mic-injection", "mic_file": "mic-injection",
                  "camera_synthetic": "camera-injection",
                  "speaker_measure": "audio-measurement"}
    for kind, port in good_ports.items():
        inst = _media(kind)
        if inst["port"] != port:
            raise AssertionError("builder port mismatch for " + kind)
        assert_valid(inst, _ptr("mediaInjection"), kind + " correct port")
    for kind, port in [("mic_tone", "camera-injection"),
                       ("mic_file", "audio-measurement"),
                       ("camera_synthetic", "mic-injection"),
                       ("speaker_measure", "camera-injection")]:
        inst = _media(kind)
        inst["port"] = port
        assert_invalid(inst, _ptr("mediaInjection"),
                       "%s wrong port %s" % (kind, port))


def test_ow27_testlineid_required_everywhere():
    names = ["call_place", "call_answer", "camera_switch", "text_send",
             "setting_set", "state_read", "media_inject"]
    for name in names:
        inst = _payload(name)
        inst.pop("testLineId", None)
        assert_invalid(inst, EXAMPLES["payload_targets"][name],
                       name + " without testLineId")


def test_ow28_emergency_policy_const_flips():
    flips = [("appliesTo", "call origination only"),
             ("evaluatedBeforeDispatch", False), ("neverDial", False),
             ("code", "TEST_LINE_BLOCKED"), ("noTestCall", False)]
    for field, val in flips:
        bad = _emergency()
        bad[field] = val
        assert_invalid(bad, _ptr("emergencyPolicy"), "flip " + field)
    bad = _emergency()
    bad["extra"] = True
    assert_invalid(bad, _ptr("emergencyPolicy"), "extra field")


def test_ow29_blocked_codes_valid():
    for code in ["TEST_LINE_BLOCKED", "EMERGENCY_NUMBER_BLOCKED"]:
        assert_valid({"code": code, "message": "blocked", "retryable": False},
                     _ptr("errorBody"), code)


def test_ow30_controller_policy_const_flips():
    flips = [("singleActiveController", False), ("takeover", "silent"),
             ("secondControllerCode", "NOT_ENABLED"),
             ("identitySource", "client_supplied"),
             ("sessionStopRequired", False)]
    for field, val in flips:
        bad = _controller()
        bad[field] = val
        assert_invalid(bad, _ptr("controllerPolicy"), "flip " + field)


def test_ow31_progress_required_fields():
    for drop in ["progressId", "seq", "operationId", "phase", "terminal",
                 "updatedAtMs"]:
        bad = _prog_running()
        del bad[drop]
        assert_invalid(bad, _ptr("progressEvent"), "missing " + drop)


def test_ow32_progress_seq_and_percent_bounds():
    for field, val in [("seq", 0), ("seq", -3), ("percent", 101),
                       ("percent", -1)]:
        bad = _prog_running()
        bad[field] = val
        assert_invalid(bad, _ptr("progressEvent"),
                       "%s=%r" % (field, val))


def test_ow33_progress_terminal_phase_combos():
    bad = _prog_completed()
    bad["terminal"] = False
    assert_invalid(bad, _ptr("progressEvent"), "completed non-terminal")
    bad = _prog_failed()
    bad["terminal"] = False
    assert_invalid(bad, _ptr("progressEvent"), "failed non-terminal")
    bad = _prog_completed()
    bad["phase"] = "cancelled"
    bad["terminal"] = False
    assert_invalid(bad, _ptr("progressEvent"), "cancelled non-terminal")
    bad = _prog_running()
    bad["phase"] = "started"
    bad["terminal"] = True
    assert_invalid(bad, _ptr("progressEvent"), "started terminal")


def test_ow34_progress_phase_invariants():
    bad = _prog_interrupted()
    del bad["interruption"]
    assert_invalid(bad, _ptr("progressEvent"), "interrupted no interruption key")
    bad = _prog_interrupted()
    del bad["interruptedBy"]
    assert_invalid(bad, _ptr("progressEvent"), "interrupted no interruptedBy")
    bad = _prog_interrupted()
    bad["error"] = {"code": "INTERNAL", "message": "x"}
    assert_invalid(bad, _ptr("progressEvent"), "interrupted with error")
    bad = _prog_failed()
    del bad["error"]
    assert_invalid(bad, _ptr("progressEvent"), "failed without error key")
    bad = _prog_running()
    bad["error"] = {"code": "INTERNAL", "message": "x"}
    assert_invalid(bad, _ptr("progressEvent"), "running with error")
    bad = _prog_running()
    bad["interruptedBy"] = "real-call"
    assert_invalid(bad, _ptr("progressEvent"), "running with interruptedBy")


def test_ow35_progress_completed_cancelled_error_gaps():
    bad = _prog_completed()
    bad["error"] = {"code": "INTERNAL", "message": "x", "retryable": False}
    assert_invalid(bad, _ptr("progressEvent"), "completed with error")
    bad = _prog_completed()
    bad["phase"] = "cancelled"
    bad["interruptedBy"] = "real-call"
    assert_invalid(bad, _ptr("progressEvent"), "cancelled with interruptedBy")
    bad = _prog_failed()
    bad["error"] = None
    assert_invalid(bad, _ptr("progressEvent"), "failed with error null")
    bad = _prog_interrupted()
    bad["interruption"] = None
    assert_invalid(bad, _ptr("progressEvent"), "interrupted interruption null")


def test_ow36_progress_sequence_harness():
    # HARNESS checks (runtime rules across events of one operationId).
    good = [_prog_running(seq=1), _prog_interrupted(seq=2)]
    for ev in good:
        assert_valid(ev, _ptr("progressEvent"), "sequence member valid")
    if not _progress_sequence_ok(good):
        raise AssertionError("valid sequence must pass harness")
    bad_seqs = [
        [_prog_running(seq=2), _prog_running(seq=1, pid=PID2)],
        [_prog_running(seq=1), _prog_running(seq=1, pid=PID2)],
        [_prog_interrupted(seq=1), _prog_failed()],
        [_prog_interrupted(seq=1), _prog_running(seq=2, pid="33333333-3333-4333-8333-333333333333")],
        [_prog_running(seq=1), _prog_running(seq=2)],
    ]
    for events in bad_seqs:
        for ev in events:
            assert_valid(ev, _ptr("progressEvent"), "bad-seq member schema-valid")
        if _progress_sequence_ok(events):
            raise AssertionError("harness must reject sequence %r"
                                 % ([e["seq"] for e in events],))


def test_ow37_background_test_on_seen_tree_valid():
    tree = _seen_tree(_bgtest_full())
    tree["capabilities"] = {"refreshPolicy": "per_response_re_read_on_refusal",
                            "backgroundModeSupported": True}
    assert_valid(tree, _ptr("seenTree"))
    bt = tree["backgroundTest"]
    required_fields = {"state", "outcome", "sessionMode", "runId", "testId",
                       "resume", "interruptedBy", "progress", "interruptions",
                       "segments", "provenBeforeInterruption",
                       "provenAfterResume"}
    if not required_fields <= set(bt):
        raise AssertionError("E backgroundTest fields missing: %r"
                             % (required_fields - set(bt),))
    if set(bt["progress"]) != {"stepsDone", "stepsTotal", "lastCheckpoint",
                                "segment"}:
        raise AssertionError("E progress shape mismatch")


def test_ow38_background_test_on_action_result_valid():
    inst = {"ok": True, "revision": "rev-9", "status": "interrupted",
            "interruptedBy": "real-call", "backgroundTest": _bgtest_full(),
            "needs": ["telephony", "mic"]}
    assert_valid(inst, _ptr("actionResult"))


def test_ow39_background_test_nested_invalid_on_seen_tree():
    bt = _bgtest_full()
    del bt["segments"][0]["startedAtMono"]
    assert_invalid(_seen_tree(bt), _ptr("seenTree"),
                   "segment missing startedAtMono nested in seenTree")


def test_ow40_mode_on_requirements_invalid():
    variants = []
    b = _mode_on(); b["visibleIndicator"] = False; variants.append(("invisible", b))
    b = _mode_on(); b["autoOffSeconds"] = 0; variants.append(("autoOff 0", b))
    b = _mode_on(); b["autoOffSeconds"] = None; variants.append(("autoOff null", b))
    b = _mode_on(); del b["autoOffSeconds"]; variants.append(("autoOff missing", b))
    b = _mode_on(); del b["autoOffAtMs"]; variants.append(("autoOffAtMs missing", b))
    b = _mode_on(); b["pairedKeyId"] = None; variants.append(("paired null", b))
    b = _mode_on(); del b["pairedKeyId"]; variants.append(("paired missing", b))
    b = _mode_on(); b["sessionsTerminatedOnOff"] = False
    variants.append(("sessionsTerminatedOnOff false", b))
    for who in ["script", "intent", "push", "backup-restore", "api"]:
        b = _mode_on(); b["activatedBy"] = who
        variants.append(("activatedBy " + who, b))
    for label, inst in variants:
        assert_invalid(inst, _ptr("modeState"), label)


def test_ow41_mode_off_nulls_invalid():
    variants = []
    b = _mode_off(); b["visibleIndicator"] = True; variants.append(("visible", b))
    b = _mode_off(); b["pairedKeyId"] = "k1"; variants.append(("paired", b))
    b = _mode_off(); b["autoOffSeconds"] = 60; variants.append(("autoOffSeconds", b))
    b = _mode_off(); b["autoOffAtMs"] = TS; variants.append(("autoOffAtMs", b))
    b = _mode_off(); b["sessionsTerminatedOnOff"] = False
    variants.append(("sessionsTerminatedOnOff", b))
    for label, inst in variants:
        assert_invalid(inst, _ptr("modeState"), "off " + label)


def test_ow42_mode_off_wire_when_off_required():
    bad = _mode_off()
    del bad["wireWhenOff"]
    assert_invalid(bad, _ptr("modeState"), "off missing wireWhenOff")
    bad = _mode_off()
    bad["wireWhenOff"] = None
    assert_invalid(bad, _ptr("modeState"), "off wireWhenOff null")


def test_ow43_mode_on_wire_when_off_present():
    bad = _mode_on()
    bad["wireWhenOff"] = _wire_off()
    assert_invalid(bad, _ptr("modeState"), "on with wireWhenOff object")
    bad = _mode_off()
    bad["indicatorKind"] = "status_bar"
    assert_invalid(bad, _ptr("modeState"), "off with indicatorKind")


def test_ow44_indicator_kind_enum():
    for kind in ["status_bar", "ongoing_notification", "lock_screen"]:
        inst = _mode_on()
        inst["indicatorKind"] = kind
        assert_valid(inst, _ptr("modeState"), "indicatorKind " + kind)
    for kind in ["silent", "debug_indicator", "none", None]:
        inst = _mode_on()
        inst["indicatorKind"] = kind
        assert_invalid(inst, _ptr("modeState"), "indicatorKind %r" % (kind,))


def test_ow45_wire_when_off_flips_via_mode_state():
    flips = [("listener", "running"), ("standInActive", True),
             ("detailedTelemetry", True), ("mutation", "call_placed"),
             ("measurableCost", "metered"), ("ifPresentedToBaseListener", "ok")]
    for field, val in flips:
        bad = _mode_off()
        bad["wireWhenOff"][field] = val
        assert_invalid(bad, _ptr("modeState"), "wireWhenOff flip " + field)


def test_ow46_capabilities_no_build_flags():
    for field in ["debugBuild", "debugOnly", "releaseBehavior", "buildType",
                  "isDebugBuild", "BuildConfig.DEBUG"]:
        bad = {"refreshPolicy": "per_response_re_read_on_refusal", field: True}
        assert_invalid(bad, _ptr("capabilities"), "capability flag " + field)


def test_ow47_background_test_resume_token_never_collected():
    # P2-A amendment (Steve ruling (4)): resumeToken is credential class,
    # NEVER COLLECTED in answers — absent or null both VALID beside
    # resumable=true; a token STRING is INVALID (leak). Request-side
    # op=resume token stays string (nd57/nd58 unchanged).
    absent = _bgtest_full()
    del absent["resumeToken"]
    assert_valid(absent, _ptr("backgroundTest"),
                 "resumable interrupted, resumeToken absent")
    assert_valid(_bgtest_full(), _ptr("backgroundTest"),
                 "resumable interrupted, resumeToken null")
    leaked = _bgtest_full()
    leaked["resumeToken"] = "tok-1"
    assert_invalid(leaked, _ptr("backgroundTest"),
                   "resumable interrupted, resumeToken string leak")


def test_ow48_background_test_ended_mode_off():
    good = {"state": "ended", "operationId": OPID, "resourcesReleased": True,
            "resumable": False, "updatedAtMs": TS + 500,
            "terminationReason": "mode-off", "interruptedBy": "mode-off",
            "outcome": "interrupted", "resume": "none", "resumeToken": None,
            "resourcesHeld": []}
    assert_valid(good, _ptr("backgroundTest"), "ended mode-off")
    for field, val in [("outcome", "completed"), ("resume", "auto"),
                       ("interruptedBy", "real-call")]:
        bad = _copy(good)
        bad[field] = val
        assert_invalid(bad, _ptr("backgroundTest"), "ended mode-off " + field)


def test_ow49_background_test_resources_consistency():
    bad = _bgtest_full()
    bad["resourcesHeld"] = ["mic"]
    assert_invalid(bad, _ptr("backgroundTest"), "interrupted still holding mic")
    bad = _bgtest_running()
    bad["resourcesHeld"] = ["mic"]
    assert_invalid(bad, _ptr("backgroundTest"), "released true but held mic")
    bad = _bgtest_running()
    bad["resourcesReleased"] = False
    bad["resourcesHeld"] = []
    assert_invalid(bad, _ptr("backgroundTest"), "released false but held empty")


def test_ow50_call_number_matches_target_harness():
    # HARNESS cross-instance check: payloadCanonicalJson number must equal
    # signed wireRequest.targetNumber (schema validates each alone).
    req = _copy(EXAMPLES["examples"]["background_request"])
    assert_valid(req, _ptr("wireRequest"))
    payload = json.loads(req["payloadCanonicalJson"])
    if payload.get("number") != req.get("targetNumber"):
        raise AssertionError("labeled request number/targetNumber mismatch")
    bad = _copy(req)
    mismatch = _copy(payload)
    mismatch["number"] = "+19999999"
    bad["payloadCanonicalJson"] = json.dumps(mismatch, sort_keys=True,
                                             separators=(",", ":"))
    assert_valid(bad, _ptr("wireRequest"), "mismatch is schema-valid alone")
    bad_payload = json.loads(bad["payloadCanonicalJson"])
    if bad_payload.get("number") == bad.get("targetNumber"):
        raise AssertionError("harness must reject number != targetNumber")


def test_ow51_session_status_minimal_and_nested_capabilities():
    assert_valid({"active": True}, _ptr("sessionStatus"), "minimal base status")
    assert_invalid({"active": True,
                    "capabilities": {"refreshPolicy":
                                     "per_response_re_read_on_refusal",
                                     "debugBuild": True}},
                   _ptr("sessionStatus"), "nested capabilities debugBuild")
    bad = {"active": True, "mode": _mode_on()}
    bad["mode"]["visibleIndicator"] = False
    assert_invalid(bad, _ptr("sessionStatus"), "nested mode on invisible")


def test_ow52_seen_node_available_actions_closed():
    assert_valid({"ref": "btn.ok", "role": "Button",
                  "availableActions": ["tap", "key"]}, _ptr("seenNode"))
    assert_invalid({"ref": "btn.ok", "role": "Button",
                    "availableActions": ["call_place"]}, _ptr("seenNode"),
                   "background op in UI action list")


def test_ow53_root_background_extension():
    good = {"backgroundExtension": {
        "version": 2, "additiveTo": "evensteven-remote-api/489-slice-a",
        "modeField": "sessionStatus.mode (runtime modeState; never a request field)",
        "sessionStateField": "sessionStatus.backgroundTest.state"}}
    assert_valid(good, "#")
    bad = _copy(good)
    bad["backgroundExtension"]["version"] = 1
    assert_invalid(bad, "#", "extension version const 2")
    bad = _copy(good)
    bad["backgroundExtension"]["unexpected"] = True
    assert_invalid(bad, "#", "extension extra field")


def test_ow54_action_name_exactly_twenty():
    expected = {"seen.get", "action.tap", "action.long_press", "action.text",
                "action.key", "action.swipe", "session.status", "session.stop",
                "session.pause", "session.resume", "action.call_place",
                "action.call_answer", "action.call_end", "action.call_hold",
                "action.call_mute", "action.camera_switch", "action.text_send",
                "action.setting_set", "action.state_read",
                "action.media_inject"}
    if set(_DEFS["actionName"]["enum"]) != expected:
        raise AssertionError("actionName enum must be exactly the 20 names")
    assert_valid("session.resume", _ptr("actionName"))
    assert_invalid("mode.on", _ptr("actionName"), "mode.on action")


def test_ow55_background_test_progress_ring_max():
    bad = _bgtest_running()
    bad["progressEvents"] = [_prog_running(seq=i + 1) for i in range(257)]
    assert_invalid(bad, _ptr("backgroundTest"), "progressEvents 257 > maxItems 256")


def test_ow56_action_result_nested_background_test_invalid():
    bt = _bgtest_full()
    del bt["interruption"]
    inst = {"ok": True, "revision": "r", "status": "interrupted",
            "interruptedBy": "real-call", "backgroundTest": bt}
    assert_invalid(inst, _ptr("actionResult"),
                   "nested backgroundTest interrupted without interruption")


# ---------------------------------------------------------------- runner

def _case_id(func_name):
    parts = func_name.split("_")
    return parts[1].upper() if len(parts) > 1 else func_name.upper()


def _main():
    tests = [(name, fn) for name, fn in list(globals().items())
             if name.startswith("test_") and callable(fn)]
    passed = 0
    failed = []
    for name, fn in tests:
        cid = _case_id(name)
        try:
            fn()
        except AssertionError as exc:
            failed.append(cid)
            print("FAIL %s (%s): %s" % (cid, name, exc))
        except Exception as exc:  # harness bug must surface as FAIL too
            failed.append(cid)
            print("FAIL %s (%s): harness error %s: %s"
                  % (cid, name, type(exc).__name__, exc))
        else:
            passed += 1
            print("PASS %s" % cid)
    print("SUMMARY: %d passed, %d failed, %d total"
          % (passed, len(failed), len(tests)))
    if failed:
        print("FAILED CASES: " + ", ".join(failed))
    return 1 if failed else 0



class BackgroundConformanceTest(unittest.TestCase):
    """CI entry point: documented by-design failures are exactly OW04/OW11
    (see docs/remote-api/background-conformance.md deviations 15-16).
    AP02/AP05 pass since the WI-2 actionPayload.value widening."""

    def test_background_conformance_suite(self):
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            _main()
        out = buf.getvalue()
        failed = set()
        for line in out.splitlines():
            if line.startswith("FAILED CASES:"):
                failed = {c.strip() for c in line.split(":", 1)[1].split(",") if c.strip()}
        self.assertEqual(failed, {"OW04", "OW11"}, out[-2000:])


if __name__ == "__main__":
    sys.exit(_main())

