# CONFORMANCE — background-mode schema final (accepted)

Scope: JSON schema + conformance slice of bg-tests joins (rc-integrate lane). Final schema: accepted/api-schema.background.json ($id evensteven-remote-api/489-slice-a+background-v2, wire v=1, bg-tests E-spec reconciled + adversarial/conformance fixes). Final examples: accepted/examples.json. Full 158-case table: conformance-cases.md (seat deliverable, bijection-checked 158 rows = 158 test functions).

## How the cases were run
- Conformance seat (143-ember): wrote stdlib-only runner (json/re/sys draft-2020-12 subset validator) + 158 cases; run: 150 passed / 8 failed pre-fix; findings F1-F7 with exact pointers; cross-checked with jsonschema 4.19.2 agree on all probed instances.
- Lead applied fixes F2/F5/F6/F7 + adversarial H1-H4/M1-M4 (see REPORT.md deviations).
- Rerun seat (137-lightning, duplicate 137-lightning same result): unchanged runner against final files: SUMMARY: 154 passed, 4 failed, 158 total; FAILED CASES: AP02, AP05, OW04, OW11; flips to PASS: AP09, OW35, OW43, OW47 (zero PASS->FAIL over-rejections). Full output: RERUN-seat.md.
- Checker (141-glyph, attached md5 fd539fd1051cb11a7a378da6eaf6426a): CONFIRMED 154/4, flips exactly as claimed, independent jsonschema spot-checks agree. (An earlier checker 143-beam DISAGREE ran a stale pre-fix variant from a purged folder - wrong md5, superseded.)
- Final adversarial spot-check of fixed schema (138-deepseek CHECKFINAL): AGREE 67/67, all H1-H4 M1-M4 F2 F5 F6 F7 landed, base additivity invariants hold, no DEBUG_ONLY/debugOnly/releaseBehavior tokens in enums/properties.
- Lead local reproduction against accepted files: same 154/4 (AP02 AP05 OW04 OW11).

## Remaining FAILs by design (deviations, see REPORT.md items 14-16)
- AP02/AP05: actionPayload.value base string typing kept verbatim (retyping would force wire v2 protocol break); call-control boolean/null and setting any-JSON carried by op-specific payload definitions; examples targets.background_action_payloads removed, payload_targets kept; payloads validate PX PASS.
- OW04: wireResponse result+error mutual exclusion not schema-expressible without touching base byte-identical envelope; runtime convention + harness check.
- OW11: NOT_ENABLED retryable=false not consted (tightening existing base code changes meaning of existing error code = protocol break per version policy); mode-off refusal instance carries retryable=false; harness check.
Harness-checked beyond single-instance JSON Schema (per schema text): interruptionPolicy mapping[i].interruptedBy == precedence[i] positional/uniqueness; progress seq monotonic/at-most-one-terminal/no-after-terminal per operationId; callPlacePayload.number == wireRequest.targetNumber after signature parse; mirrors equal backgroundTest when present.

## Run output (rerun seat, verbatim tail)
SUMMARY: 154 passed, 4 failed, 158 total
FAILED CASES: AP02, AP05, OW04, OW11
Exit code: 1 (runner contract: non-zero on FAIL; the 4 FAILs are the documented deviations above)
