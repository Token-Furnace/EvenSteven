package org.evensteven.phone.ui

import org.evensteven.phone.data.RoleConsent
import org.evensteven.phone.data.RoleConsent.CALLS
import org.evensteven.phone.data.RoleConsent.TEXTS
import org.evensteven.phone.ui.setup.SetupDecisions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** #1644: one information pop-up for roles chosen in Android, after the guide and once ever. */
class HeldRoleNoticeTest {

    /** One phone: what is stored outlives the process, what is saved outlives rotation. */
    private class Phone(var held: Set<RoleConsent>, var guideOwed: Boolean = false) {
        val agreed = mutableSetOf<RoleConsent>()
        var recorded = false
        var process = 0
        var openedIn: String? = null
        var guideDeferred = false
        var call = false
        var page = false
        var dialpad = false
        var event = false
        var consent = false

        val guideShows get() = SetupDecisions.wizardShows(guideOwed, guideDeferred, if (call) setOf("call") else emptySet())

        /** The names on the pop-up that is on screen now; empty = none. */
        fun look(): Set<RoleConsent> {
            if (call) guideDeferred = true
            val may = mayExplainHeldRole(call, dialpad, event, consent, guideShows || page, guideOwed)
            if (!heldRoleNoticeOpen(openedIn, "$process") &&
                heldRoleNotice(may, recorded, held) { it in agreed }.isNotEmpty()
            ) openedIn = "$process"
            val names = if (heldRoleNoticeOpen(openedIn, "$process") && may) held else emptySet()
            if (names.isNotEmpty()) recorded = true
            assertFalse("guide and pop-up together", guideShows && names.isNotEmpty())
            return names
        }

        fun close() { openedIn = null }
        fun closeGuide() { guideOwed = false }
        fun nextStart() { process++; openedIn = null; guideDeferred = false }
        fun processDeathAndRestore() { process++ }
    }

    private val none = emptySet<RoleConsent>()

    @Test
    fun a_afterTheGuideIsClosedThePopUpComesInTheSameStart() {
        for (held in listOf(setOf(CALLS), setOf(TEXTS), setOf(CALLS, TEXTS))) {
            val phone = Phone(held, guideOwed = true)
            assertTrue(phone.guideShows)
            assertEquals(none, phone.look())
            phone.closeGuide()
            assertEquals(held, phone.look())
        }
    }

    @Test
    fun b_agreeForEveryHeldRoleNeedsNoPopUp() {
        val phone = Phone(none, guideOwed = true)
        phone.agreed += CALLS
        phone.held = setOf(CALLS)
        phone.closeGuide()
        assertEquals(none, phone.look())
        assertFalse(phone.recorded)
        // A second held role that nobody agreed to: both held roles are named.
        phone.held = setOf(CALLS, TEXTS)
        assertEquals(setOf(CALLS, TEXTS), phone.look())
    }

    @Test
    fun b_notNowAndThenChosenInAndroidStillGetsThePopUp() {
        val phone = Phone(none)
        assertEquals(none, phone.look())
        phone.held = setOf(TEXTS)
        assertEquals(setOf(TEXTS), phone.look())
    }

    @Test
    fun c_anUpdateWithoutTheGuideShowsOnlyThePopUpAndOnlyForAHeldRole() {
        assertEquals(setOf(CALLS), Phone(setOf(CALLS)).look())
        assertEquals(none, Phone(none).look())
    }

    @Test
    fun d_aCallComesFirstAndThePopUpFollowsInTheSameStart() {
        val phone = Phone(setOf(CALLS))
        phone.call = true
        assertEquals(none, phone.look())
        assertFalse("not shown, so not recorded", phone.recorded)
        phone.call = false
        assertEquals(setOf(CALLS), phone.look())
        // A call while it is open hides it; it is back afterwards, until it is closed.
        phone.call = true
        assertEquals(none, phone.look())
        phone.call = false
        assertEquals(setOf(CALLS), phone.look())
    }

    @Test
    fun d_aGuideThatStoodAsideForACallComesBackFirstAtTheNextStart() {
        val phone = Phone(setOf(CALLS), guideOwed = true)
        phone.call = true
        assertEquals(none, phone.look())
        phone.call = false
        assertFalse(phone.guideShows)
        assertEquals("the guide is still owed", none, phone.look())
        phone.nextStart()
        assertTrue(phone.guideShows)
        assertEquals(none, phone.look())
        phone.closeGuide()
        assertEquals(setOf(CALLS), phone.look())
    }

    @Test
    fun e_onceMeansOnce() {
        val phone = Phone(setOf(CALLS))
        assertEquals(setOf(CALLS), phone.look())
        // Rotation keeps the open pop-up; it is not a second one.
        assertEquals(setOf(CALLS), phone.look())
        phone.close()
        assertEquals(none, phone.look())
        phone.held = setOf(CALLS, TEXTS)
        assertEquals("a role gained later", none, phone.look())
        phone.nextStart()
        assertEquals(none, phone.look())
    }

    @Test
    fun e_processDeathAfterShowingDoesNotBringItBackButDeathBeforeDoes() {
        val shown = Phone(setOf(CALLS))
        assertEquals(setOf(CALLS), shown.look())
        shown.processDeathAndRestore()
        assertEquals(none, shown.look())

        val waiting = Phone(setOf(CALLS), guideOwed = true)
        assertEquals(none, waiting.look())
        waiting.processDeathAndRestore()
        waiting.closeGuide()
        assertEquals(setOf(CALLS), waiting.look())
    }

    @Test
    fun itWaitsForEverythingItMustNotCover() {
        val covers = listOf<(Phone, Boolean) -> Unit>(
            { p, on -> p.page = on }, { p, on -> p.dialpad = on },
            { p, on -> p.event = on }, { p, on -> p.consent = on },
        )
        covers.forEach { set ->
            val phone = Phone(setOf(TEXTS))
            set(phone, true)
            assertEquals(none, phone.look())
            assertFalse(phone.recorded)
            set(phone, false)
            assertEquals(setOf(TEXTS), phone.look())
        }
    }

    private fun source(path: String) = listOf(File(path), File("app/$path")).first { it.exists() }.readText()

    @Test
    fun theAppAsksTheseRules() {
        val main = source("src/main/java/org/evensteven/phone/ui/MainActivity.kt")
        val wiring = main.substringAfter("val mayExplain = mayExplainHeldRole(").substringBefore("\n    )\n")
        listOf(
            "callUp = callState.primaryCall != null,",
            "dialpadOpen = showDialpad,",
            "eventWaiting = incomingEvent != null || heldRow != null || showReportHeld,",
            "consentOpen = shownRoleConsent.value != null,",
            "setupVisible = setup.visible,",
            "setupOwed = setup.owed,",
        ).forEach { assertTrue(it, wiring.contains(it)) }
        val dialog = main.substringAfter("if (heldRoleNoticeOpen && mayExplain && heldRoles.isNotEmpty()) {")
            .substringBefore("\n    }\n")
        assertTrue(dialog.contains("HeldRoleNoticeStore.markShown(context)"))
        assertTrue(dialog.contains("HeldRoleInfoDialog(heldRoles)"))
        assertEquals("recorded only there", 2, main.split("HeldRoleNoticeStore.markShown(").size)
        listOf("RoleWayOutDialog", "onExplainSimCalls").forEach { assertFalse(it, main.contains(it)) }
    }

    @Test
    fun thePopUpHasTheApprovedWords() {
        val strings = source("src/main/res/values/strings.xml")
        fun value(name: String) = strings.substringAfter("name=\"$name\" translatable=\"false\">")
            .substringBefore("</string>").replace("\\'", "'").split("\\n").filter { it.isNotEmpty() }
        val calls = "• Shows your recent calls"
        val texts = "• Receives and sends your texts"
        mapOf(
            "both" to ("calls and texts" to listOf(calls, texts)),
            "calls" to ("calls" to listOf(calls)),
            "texts" to ("texts" to listOf(texts)),
        ).forEach { (key, words) ->
            assertEquals(listOf("You've chosen EvenSteven for ${words.first}"), value("role_held_${key}_title"))
            assertEquals(
                listOf("Here's what it does on this phone:") + words.second +
                    listOf("• Shows names from your contacts", "You can change this in Android settings"),
                value("role_held_${key}_body"),
            )
        }
    }
}
