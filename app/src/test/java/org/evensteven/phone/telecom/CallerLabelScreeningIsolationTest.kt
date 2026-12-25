package org.evensteven.phone.telecom

import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import android.telecom.TelecomManager
import org.evensteven.phone.data.applyPersonalLabel
import org.evensteven.phone.data.callerLabelKey
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.model.CallerPresentation as ModelCallerPresentation
import org.evensteven.phone.model.presentationAllowsIdentity
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.IncomingCall
import org.evensteven.phone.screening.RejectReason
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.ScreeningDecision
import org.evensteven.phone.screening.ScreeningRules
import org.evensteven.phone.ui.personalLabelEligible
import org.evensteven.phone.ui.recentPersonalLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #37 follow-up: a personal caller label is presentation-only and can
 * never change a screening decision or leak a hidden caller identity.
 *
 * The screening input has no label field by construction:
 * [IncomingCall] is (number, presentation, identity) only. The test is kept
 * structurally honest by building it through the same pieces production uses
 * in [org.evensteven.phone.telecom.ScreeningCallScreeningService]:
 * - `Call.Details.toIncomingCall` (ScreeningCallScreeningService.kt:110-125)
 *   reads `handle?.schemeSpecificPart`, maps `handlePresentation` with
 *   [toScreeningPresentation] (lines 134-142) and attributes identity with
 *   [callerIdentity] (lines 90-100);
 * - labels only ever live on [UnifiedCallRecord] and are joined onto history
 *   rows by [applyPersonalLabel] (data/CallHistoryJoin.kt:50-59).
 *
 * [recordToIncomingCall] mirrors that boundary: the label is not a parameter,
 * so no label state can cross into screening.
 */
class CallerLabelScreeningIsolationTest {

    /**
     * Record-like input -> screening input, mirroring production
     * (`Call.Details.toIncomingCall`, ScreeningCallScreeningService.kt:110-125):
     * number = handle scheme-specific part, presentation = handlePresentation
     * mapped by [toScreeningPresentation], identity = [callerIdentity] of the
     * Telecom display name. The personal label deliberately has no parameter.
     */
    private fun recordToIncomingCall(
        number: String?,
        presentation: Int,
        displayName: String?,
        sdkInt: Int = 35,
        contactsPermissionGranted: Boolean = true,
    ): IncomingCall = IncomingCall(
        number = number,
        presentation = presentation.toScreeningPresentation(),
        identity = callerIdentity(
            displayName = displayName,
            sdkInt = sdkInt,
            contactsPermissionGranted = contactsPermissionGranted,
        ),
    )

    private fun record(
        number: String,
        name: String = "Unknown",
        source: CallerNameSource = CallerNameSource.UNKNOWN,
        personalLabel: String? = null,
    ) = UnifiedCallRecord(
        uniqueKey = "cell_1",
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "SIM 1",
        remoteNumber = number,
        remoteName = name,
        nameSource = source,
        personalLabel = personalLabel,
        direction = CallDirection.INCOMING,
        timestampMs = 1_700_000_000_000L,
        durationSec = 0L,
    )

    /** One screening scenario plus the record-side label states to vary. */
    private data class Scenario(
        val name: String,
        val number: String,
        val presentation: Int,
        val displayName: String?,
        val config: ScreeningConfig,
        val expected: ScreeningDecision,
    )

    private val scenarios = listOf(
        Scenario(
            name = "default allow unsaved",
            number = "+12045550199",
            presentation = TelecomManager.PRESENTATION_ALLOWED,
            displayName = null,
            config = ScreeningConfig(enabled = true),
            expected = ScreeningDecision.AllowRing,
        ),
        Scenario(
            name = "contacts-only saved",
            number = "+12045550199",
            presentation = TelecomManager.PRESENTATION_ALLOWED,
            displayName = "Bug",
            config = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT)),
            expected = ScreeningDecision.AllowRing,
        ),
        Scenario(
            name = "contacts-only unsaved",
            number = "+12045550199",
            presentation = TelecomManager.PRESENTATION_ALLOWED,
            displayName = null,
            config = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT)),
            expected = ScreeningDecision.Reject(RejectReason.UNKNOWN),
        ),
        Scenario(
            name = "explicit allow unsaved",
            number = "+12045550199",
            presentation = TelecomManager.PRESENTATION_ALLOWED,
            displayName = null,
            config = ScreeningConfig(
                enabled = true,
                actions = rejecting(CallRule.NOT_CONTACT),
                explicitAllow = setOf("+12045550199"),
            ),
            expected = ScreeningDecision.AllowRing,
        ),
        Scenario(
            name = "explicit deny saved",
            number = "+12045550199",
            presentation = TelecomManager.PRESENTATION_ALLOWED,
            displayName = "Bug",
            config = ScreeningConfig(
                enabled = true,
                explicitDeny = setOf("+12045550199"),
            ),
            expected = ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
        ),
    )

    /**
     * Label states as the repository would see them across refreshes: never
     * set, set, edited, and removed (the row is rebuilt from source, so a
     * removed label is an absent map entry on a fresh record, not a stale
     * field - [applyPersonalLabel] never clears an old value by design).
     */
    private fun labelStates(number: String): List<Pair<String, Map<String, String>>> {
        val key = callerLabelKey(number)
        return listOf(
            "no label" to emptyMap(),
            "label set" to mapOf(key to "Spam?"),
            "label edited" to mapOf(key to "Scam? (edited)"),
            "label removed" to emptyMap(),
        )
    }

    @Test
    fun `personal label never alters the screening decision`() {
        for (scenario in scenarios) {
            val baseRecord = record(
                number = scenario.number,
                name = scenario.displayName ?: "Unknown",
                source = if (scenario.displayName != null) {
                    CallerNameSource.CONTACT
                } else {
                    CallerNameSource.NUMBER
                },
            )
            val baselineCall = recordToIncomingCall(
                number = baseRecord.remoteNumber,
                presentation = scenario.presentation,
                displayName = scenario.displayName,
            )
            val baseline = ScreeningRules.decide(baselineCall, scenario.config)
            assertEquals(scenario.name, scenario.expected, baseline)

            for ((stateName, labels) in labelStates(scenario.number)) {
                val labeled = applyPersonalLabel(baseRecord, labels)
                // The join annotates only: identity fields are untouched.
                assertEquals(baseRecord.remoteNumber, labeled.remoteNumber)
                assertEquals(baseRecord.remoteName, labeled.remoteName)
                assertEquals(baseRecord.nameSource, labeled.nameSource)
                // The label really attached (or really stayed absent), so the
                // decision equality below is not vacuous.
                assertEquals(stateName, labels.values.firstOrNull(), labeled.personalLabel)

                val call = recordToIncomingCall(
                    number = labeled.remoteNumber,
                    presentation = scenario.presentation,
                    displayName = scenario.displayName,
                )
                assertEquals(
                    "${scenario.name} / $stateName",
                    baseline,
                    ScreeningRules.decide(call, scenario.config),
                )
            }
        }
    }

    @Test
    fun `hidden number presentations disallow identity lookup`() {
        val hiddenNumberPresentations = listOf(
            ModelCallerPresentation.RESTRICTED,
            ModelCallerPresentation.UNAVAILABLE,
            ModelCallerPresentation.PAYPHONE,
        )
        for (numberPres in hiddenNumberPresentations) {
            val decision = presentationAllowsIdentity(
                numberPres = numberPres,
                namePres = ModelCallerPresentation.ALLOWED,
            )
            assertFalse("numberPres=$numberPres must not allow lookup", decision.allowLookup)
        }
        // RESTRICTED/UNAVAILABLE also hide the populated number; PAYPHONE
        // shows it but still never looks it up (core-model CallerPresentation.kt:69-78).
        assertFalse(
            presentationAllowsIdentity(
                ModelCallerPresentation.RESTRICTED,
                ModelCallerPresentation.ALLOWED,
            ).showNumber,
        )
        assertFalse(
            presentationAllowsIdentity(
                ModelCallerPresentation.UNAVAILABLE,
                ModelCallerPresentation.ALLOWED,
            ).showNumber,
        )
        assertTrue(
            presentationAllowsIdentity(
                ModelCallerPresentation.PAYPHONE,
                ModelCallerPresentation.ALLOWED,
            ).showNumber,
        )
    }

    @Test
    fun `blank and sentinel numbers never display or join a personal label`() {
        for (number in listOf("", "   ", "-1", "-2", "-3")) {
            val labeled = record(number = number, personalLabel = "Spam?")
            assertFalse("number='$number'", personalLabelEligible(labeled))
            assertNull("number='$number'", recentPersonalLabel(labeled))
        }

        // The join is gated by the same predicate. canonicalFavoriteNumber
        // strips "-1" to "1" and "" to "", so these map entries WOULD attach
        // without the sentinel/blank gate.
        val sentinel = record(number = "-1")
        assertEquals("1", callerLabelKey(sentinel.remoteNumber))
        assertNull(
            applyPersonalLabel(sentinel, mapOf("1" to "Spam")).personalLabel,
        )
        val blank = record(number = "")
        assertEquals("", callerLabelKey(blank.remoteNumber))
        assertNull(
            applyPersonalLabel(blank, mapOf("1" to "Spam")).personalLabel,
        )
        assertNull(
            applyPersonalLabel(blank, mapOf("" to "Spam")).personalLabel,
        )

        // Positive control: the same join does attach to a visible number.
        val visible = record(number = "5550100")
        assertEquals(
            "Spam",
            applyPersonalLabel(visible, mapOf("5550100" to "Spam")).personalLabel,
        )
    }

    @Test
    fun `blank display name never yields a saved identity`() {
        for (sdkInt in listOf(26, 29, 30, 35)) {
            for (granted in listOf(false, true)) {
                for (blank in listOf(null, "", "   ")) {
                    val identity = callerIdentity(
                        displayName = blank,
                        sdkInt = sdkInt,
                        contactsPermissionGranted = granted,
                    )
                    // Saved is only ever produced from a non-blank Telecom
                    // display name; a blank name can never carry a hidden
                    // number or name into a saved identity.
                    assertFalse(
                        "sdk=$sdkInt granted=$granted blank='$blank'",
                        identity is CallerIdentity.Saved,
                    )
                }
            }
        }
        // Only RESTRICTED becomes WITHHELD at the boundary; payphone and
        // unavailable presentations fail open (ScreeningCallScreeningService.kt:134-142).
        assertEquals(
            CallerPresentation.WITHHELD,
            TelecomManager.PRESENTATION_RESTRICTED.toScreeningPresentation(),
        )
        assertEquals(
            CallerPresentation.UNKNOWN,
            TelecomManager.PRESENTATION_PAYPHONE.toScreeningPresentation(),
        )
        assertEquals(
            CallerPresentation.UNAVAILABLE,
            TelecomManager.PRESENTATION_UNAVAILABLE.toScreeningPresentation(),
        )
    }

    @Test
    fun `withheld presentation is decided before number lists and never rejects from a label`() {
        // A withheld call carries no trustworthy number; "-1" is the sentinel
        // some providers write. Both normalize to "1", so the deny/allow
        // entries below WOULD match if the withheld gate were not first
        // (ScreeningRules.decide, screening-core ScreeningRules.kt:75-78 vs 85-97).
        val withheldCall = recordToIncomingCall(
            number = "-1",
            presentation = TelecomManager.PRESENTATION_RESTRICTED,
            displayName = null,
        )
        assertEquals(CallerPresentation.WITHHELD, withheldCall.presentation)

        val withLists = ScreeningConfig(
            enabled = true,
            actions = rejecting(CallRule.NOT_CONTACT),
            explicitDeny = setOf("-1"),
            explicitAllow = setOf("-1"),
        )
        // Deny wins over allow for ordinary calls, but not here: the withheld
        // gate returns before the number is even normalized.
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(withheldCall, withLists))
        assertFalse(ScreeningRules.decide(withheldCall, withLists) is ScreeningDecision.Reject)

        val rejectWithheld = withLists.copy(actions = rejecting(CallRule.HIDDEN))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.WITHHELD),
            ScreeningRules.decide(withheldCall, rejectWithheld),
        )
        // Allow list is equally unreachable: reject-withheld alone decides.
        assertEquals(
            ScreeningDecision.Reject(RejectReason.WITHHELD),
            ScreeningRules.decide(withheldCall, rejectWithheld.copy(explicitAllow = setOf("-1"))),
        )

        // Same for a null/empty number with a matching (empty) deny entry.
        for (number in listOf(null, "")) {
            val call = recordToIncomingCall(
                number = number,
                presentation = TelecomManager.PRESENTATION_RESTRICTED,
                displayName = null,
            )
            assertEquals(
                ScreeningDecision.AllowRing,
                ScreeningRules.decide(
                    call,
                    ScreeningConfig(enabled = true, actions = rejecting(), explicitDeny = setOf("")),
                ),
            )
            assertEquals(
                ScreeningDecision.Reject(RejectReason.WITHHELD),
                ScreeningRules.decide(
                    call,
                    ScreeningConfig(enabled = true, actions = rejecting(CallRule.HIDDEN), explicitDeny = setOf("")),
                ),
            )
        }
    }
}

/** Refuses the callers of [rules] on every line; the other rules do nothing. */
private fun rejecting(vararg rules: CallRule) = ScreeningActions(
    mapOf(
        ScreeningActions.ALL_LINES to listOf(CallRule.HIDDEN, CallRule.NOT_CONTACT, CallRule.SCAM_CODE, CallRule.COUNTRY)
            .associateWith { if (it in rules) CallAction.REJECT else CallAction.OFF }
    )
)
