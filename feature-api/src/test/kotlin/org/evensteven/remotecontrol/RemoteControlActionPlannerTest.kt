package org.evensteven.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #489 W3: payload codec + planner decisions, incl. the emergency
 * hard-block paths (targetNumber, TEXT arming, dialpad-value + call
 * button) and node-state refusals. Pure JVM.
 */
class RemoteControlActionPlannerTest {

    private fun node(
        nodeId: String,
        testTag: String? = null,
        clickable: Boolean = false,
        editable: Boolean = false,
        enabled: Boolean = true,
        value: String? = null,
    ) = SeenNode(
        nodeId = nodeId,
        testTag = testTag,
        clickable = clickable,
        editable = editable,
        enabled = enabled,
        value = value,
    )

    private fun snapshotWith(vararg nodes: SeenNode) = SeenScreenSnapshot(
        capturedAtMs = 1L,
        activityName = "Probe",
        remoteControlActive = true,
        root = SeenNode(nodeId = "root", children = nodes.toList()),
    )

    private fun dialerSnapshot(dialedValue: String?) = snapshotWith(
        node(
            nodeId = "dialpad_number_textfield",
            testTag = "dialpad_number_textfield",
            editable = true,
            value = dialedValue,
        ),
        node(
            nodeId = "dialpad_single_pill_call_button",
            testTag = "dialpad_single_pill_call_button",
            clickable = true,
        ),
        node(
            nodeId = "main_lines_settings_button",
            testTag = "main_lines_settings_button",
            clickable = true,
        ),
    )

    // ---------------------------------------------------------------
    // Payload writer/parser
    // ---------------------------------------------------------------

    @Test
    fun payloadRoundtripsEveryKind() {
        val cases = listOf(
            RemoteControlActionRequest(RemoteControlActionKind.SEEN),
            RemoteControlActionRequest(
                RemoteControlActionKind.TAP,
                targetId = "incall_mute_tile",
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.TEXT,
                targetId = "dialpad_number_textfield",
                text = "+1 (902) 555-0100 \"x\" \\ ✓\n",
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.KEY,
                key = "back",
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.DTMF,
                digit = '#',
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.TAP,
                targetId = "dialpad_single_pill_call_button",
                targetNumber = "9025550100",
            ),
        )
        for (request in cases) {
            assertEquals(request, RemoteControlActionPayload.parse(
                RemoteControlActionPayload.toCanonicalJson(request),
            ))
        }
    }

    @Test
    fun payloadWriterKeyOrderIsFixedAndNullsEmitted() {
        val json = RemoteControlActionPayload.toCanonicalJson(
            RemoteControlActionRequest(RemoteControlActionKind.SEEN),
        )
        assertEquals(
            """{"action":"seen","targetId":null,"text":null,"key":null,"digit":null,"targetNumber":null}""",
            json,
        )
    }

    @Test
    fun payloadParseRejectsShapeViolations() {
        val rejected = listOf(
            // trailing garbage / not an object
            """{"action":"seen"}x""",
            """{"action":"seen"} """,
            """[]""",
            """"""",
            // duplicate + unknown keys
            """{"action":"seen","action":"seen"}""",
            """{"action":"seen","bogus":null}""",
            """{"Action":"seen"}""",
            // non-string values
            """{"action":7}""",
            """{"action":"dtmf","digit":7}""",
            """{"action":"tap","targetId":true}""",
            // bad escapes / raw control char / unterminated
            """{"action":"text","targetId":"a","text":"\x"}""",
            "{\"action\":\"text\",\"targetId\":\"a\",\"text\":\"b\tc\"}",
            """{"action":"text","targetId":"a","text":"unterminated}""",
            // missing/unknown action
            """{"targetId":"x"}""",
            """{"action":null}""",
            """{"action":"TAP","targetId":"x"}""",
            """{"action":"bogus"}""",
            // per-kind requirements
            """{"action":"seen","targetId":"x"}""",
            """{"action":"tap"}""",
            """{"action":"tap","targetId":"  "}""",
            """{"action":"tap","targetId":"x","text":"y"}""",
            """{"action":"text","targetId":"x"}""",
            """{"action":"key","key":"f5"}""",
            """{"action":"key"}""",
            """{"action":"dtmf"}""",
            """{"action":"dtmf","digit":"12"}""",
            """{"action":"dtmf","digit":"x"}""",
            """{"action":"dtmf","digit":"5","targetId":"incall_dtmf_key_5"}""",
        )
        for (json in rejected) {
            assertNull("expected reject: $json", RemoteControlActionPayload.parse(json))
        }
    }

    @Test
    fun payloadParseAcceptsShuffledKeysAndWhitespace() {
        val parsed = RemoteControlActionPayload.parse(
            """{ "digit" : "5" , "action" : "dtmf" , "targetNumber" : "600" }""",
        )
        assertEquals(
            RemoteControlActionRequest(
                RemoteControlActionKind.DTMF,
                digit = '5',
                targetNumber = "600",
            ),
            parsed,
        )
        // Empty TEXT clears the field: valid.
        val cleared = RemoteControlActionPayload.parse(
            """{"action":"text","targetId":"dialpad_number_textfield","text":""}""",
        )
        assertEquals("", cleared?.text)
    }

    // ---------------------------------------------------------------
    // Planner node-state decisions
    // ---------------------------------------------------------------

    @Test
    fun plannerSeenTapTextKeyDtmfHappyPaths() {
        val snap = snapshotWith(
            node("incall_mute_tile", "incall_mute_tile", clickable = true),
            node("field", "dialpad_number_textfield", editable = true, value = ""),
            node("incall_dtmf_key_5", "incall_dtmf_key_5", clickable = true),
            node("incall_dtmf_key_star", "incall_dtmf_key_star", clickable = true),
            node("incall_dtmf_key_hash", "incall_dtmf_key_hash", clickable = true),
        )
        assertEquals(
            RemoteControlActionPlan.Seen,
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(RemoteControlActionKind.SEEN),
            ),
        )
        assertEquals(
            RemoteControlActionPlan.Tap("incall_mute_tile"),
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(RemoteControlActionKind.TAP, targetId = "incall_mute_tile"),
            ),
        )
        assertEquals(
            RemoteControlActionPlan.SetText("field", "902"),
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TEXT,
                    targetId = "dialpad_number_textfield",
                    text = "902",
                ),
            ),
        )
        assertEquals(
            RemoteControlActionPlan.KeyPress("enter"),
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(RemoteControlActionKind.KEY, key = "enter"),
            ),
        )
        assertEquals(
            RemoteControlActionPlan.Dtmf("incall_dtmf_key_star", '*'),
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(RemoteControlActionKind.DTMF, digit = '*'),
            ),
        )
        assertEquals(
            RemoteControlActionPlan.Dtmf("incall_dtmf_key_hash", '#'),
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(RemoteControlActionKind.DTMF, digit = '#'),
            ),
        )
    }

    @Test
    fun plannerRefusesNotFoundNotClickableNotEditableAndBadShape() {
        val snap = snapshotWith(
            node("plain_text", "some_text"),
            node("off_button", "off_button", clickable = true, enabled = false),
            node("ro_field", "ro_field"),
        )
        fun plan(req: RemoteControlActionRequest) = RemoteControlActionPlanner.plan(snap, req)

        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_FOUND),
            plan(RemoteControlActionRequest(RemoteControlActionKind.TAP, targetId = "missing")),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE),
            plan(RemoteControlActionRequest(RemoteControlActionKind.TAP, targetId = "some_text")),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE),
            plan(RemoteControlActionRequest(RemoteControlActionKind.TAP, targetId = "off_button")),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_EDITABLE),
            plan(
                RemoteControlActionRequest(
                    RemoteControlActionKind.TEXT,
                    targetId = "ro_field",
                    text = "x",
                ),
            ),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_FOUND),
            plan(RemoteControlActionRequest(RemoteControlActionKind.DTMF, digit = '3')),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST),
            plan(RemoteControlActionRequest(RemoteControlActionKind.KEY, key = "f5")),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST),
            plan(RemoteControlActionRequest(RemoteControlActionKind.TAP)),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST),
            plan(RemoteControlActionRequest(RemoteControlActionKind.DTMF, digit = 'x')),
        )
    }

    // ---------------------------------------------------------------
    // Emergency hard-block (planner layer, defense in depth)
    // ---------------------------------------------------------------

    @Test
    fun plannerBlocksEmergencyTargetNumberForAllNonSeenKinds() {
        val snap = dialerSnapshot("9025550100")
        for (req in listOf(
            RemoteControlActionRequest(
                RemoteControlActionKind.TAP,
                targetId = "main_lines_settings_button",
                targetNumber = "9-1-1",
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.DTMF,
                digit = '9',
                targetNumber = "tel:112",
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.TEXT,
                targetId = "dialpad_number_textfield",
                text = "600",
                targetNumber = "+911",
            ),
        )) {
            assertEquals(
                RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER),
                RemoteControlActionPlanner.plan(snap, req),
            )
        }
        // SEEN is read-only: an emergency targetNumber does not block it.
        assertEquals(
            RemoteControlActionPlan.Seen,
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(
                    RemoteControlActionKind.SEEN,
                    targetNumber = "911",
                ),
            ),
        )
    }

    @Test
    fun plannerBlocksTextArmingAnEmergencyNumberButAllowsLongerLookalike() {
        val snap = dialerSnapshot("")
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER),
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TEXT,
                    targetId = "dialpad_number_textfield",
                    text = "911",
                ),
            ),
        )
        // "9115550100" is a normal long number, not an emergency target.
        assertTrue(
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TEXT,
                    targetId = "dialpad_number_textfield",
                    text = "9115550100",
                ),
            ) is RemoteControlActionPlan.SetText,
        )
    }

    @Test
    fun plannerBlocksCallButtonTapWhenDialpadHoldsEmergencyButNotOtherTaps() {
        val armed = dialerSnapshot("911")
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER),
            RemoteControlActionPlanner.plan(
                armed,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TAP,
                    targetId = "dialpad_single_pill_call_button",
                ),
            ),
        )
        // Same armed dialpad, unrelated tap still plans fine.
        assertTrue(
            RemoteControlActionPlanner.plan(
                armed,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TAP,
                    targetId = "main_lines_settings_button",
                ),
            ) is RemoteControlActionPlan.Tap,
        )
        // Emergency check precedes node lookup: absent call button still
        // reports EMERGENCY_NUMBER (fail-closed ordering).
        val noButton = snapshotWith(
            node(
                "dialpad_number_textfield",
                "dialpad_number_textfield",
                editable = true,
                value = "112",
            ),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER),
            RemoteControlActionPlanner.plan(
                noButton,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TAP,
                    targetId = "dialpad_single_pill_call_button",
                ),
            ),
        )
        // Long lookalike number in the field does not block the call tap.
        val longNumber = dialerSnapshot("9115550100")
        assertTrue(
            RemoteControlActionPlanner.plan(
                longNumber,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TAP,
                    targetId = "dialpad_single_pill_call_button",
                ),
            ) is RemoteControlActionPlan.Tap,
        )
    }

    @Test
    fun auditMappingMirrorsPlanOutcomes() {
        assertEquals(
            RemoteControlAuditOutcome.REJECTED_EMERGENCY,
            RemoteControlActionAudit.auditOutcomeFor(
                RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER),
                dispatched = false,
            ),
        )
        assertEquals(
            RemoteControlAuditOutcome.REJECTED_CONFLICT,
            RemoteControlActionAudit.auditOutcomeFor(
                RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_FOUND),
                dispatched = false,
            ),
        )
        assertEquals(
            RemoteControlAuditOutcome.REJECTED_MALFORMED,
            RemoteControlActionAudit.auditOutcomeFor(
                RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST),
                dispatched = false,
            ),
        )
        assertEquals(
            RemoteControlAuditOutcome.ACCEPTED,
            RemoteControlActionAudit.auditOutcomeFor(
                RemoteControlActionPlan.Tap("x"),
                dispatched = true,
            ),
        )
        assertEquals(
            RemoteControlAuditOutcome.REJECTED_CONFLICT,
            RemoteControlActionAudit.auditOutcomeFor(
                RemoteControlActionPlan.Tap("x"),
                dispatched = false,
            ),
        )
    }
}
