package org.evensteven.phone.ui

import org.evensteven.phone.data.RoleConsent
import org.evensteven.phone.data.RoleConsent.CALLS
import org.evensteven.phone.data.RoleConsent.TEXTS
import org.evensteven.phone.sms.eligibility.checkHeldTexts
import org.evensteven.phone.ui.setup.SetupDecisions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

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
        var textsChecked: () -> Boolean = { true }
        var heldText: () -> HeldTextRow? = { null }
        var report = false

        val guideShows get() = SetupDecisions.wizardShows(guideOwed, guideDeferred, if (call) setOf("call") else emptySet())

        /** The names on the pop-up that is on screen now; empty = none. */
        fun look(): Set<RoleConsent> {
            if (call) guideDeferred = true
            val may = mayExplainHeldRole(
                call, dialpad, event || report || heldText() != null, consent, guideShows || page, guideOwed, textsChecked(),
            )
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

    private companion object { const val ROLE_HELD = "role held" }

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

    /** A start with the texting role; the search for held texts runs on its own thread, held back by [release]. */
    private fun startWithSlowSearch(
        release: CountDownLatch,
        queue: () -> Unit = {},
        journal: () -> Unit = {},
        phone: Phone = Phone(setOf(TEXTS)),
    ): Pair<Phone, Thread> {
        val check = HeldTextCheck()
        val ended = check.begin(ROLE_HELD)
        phone.textsChecked = { check.isDone(ROLE_HELD) }
        val search = thread { checkHeldTexts({ release.await(); queue() }, journal, ended) }
        return phone to search
    }

    @Test
    fun f_aStoredTextThatIsReadLateStillComesBeforeThePopUp() {
        for (fromJournal in listOf(false, true)) {
            var state = HeldTextLive.State()
            val found = { state = state.copy(waiting = listOf(HeldTextRow("5550100", "text", "", "", id = 1))) }
            val release = CountDownLatch(1)
            val (phone, search) = startWithSlowSearch(
                release, queue = { if (!fromJournal) found() }, journal = { if (fromJournal) found() },
            )
            phone.heldText = { state.popup(null) }
            repeat(10) { assertEquals("frame $it, the search still runs", none, phone.look()) }
            release.countDown()
            search.join()
            repeat(3) { assertEquals("the text is on screen", none, phone.look()) }
            phone.report = true
            state = HeldTextLive.State()
            assertEquals("its report is open", none, phone.look())
            assertFalse("never shown, so not recorded", phone.recorded)
            phone.report = false
            assertEquals(setOf(TEXTS), phone.look())
            assertTrue(phone.recorded)
            phone.close()
            assertEquals("exactly once", none, phone.look())
        }
    }

    @Test
    fun f_anEmptyOrFailedSearchLetsThePopUpComeNormally() {
        val outcomes = listOf<() -> Unit>({}, { error("database is locked") })
        for (queue in outcomes) for (journal in outcomes) {
            val release = CountDownLatch(1)
            val (phone, search) = startWithSlowSearch(release, queue, journal)
            assertEquals(none, phone.look())
            release.countDown()
            search.join()
            assertEquals(setOf(TEXTS), phone.look())
        }
    }

    @Test
    fun f_onlyTheNewestSearchForTheRoleHeldNowCounts() {
        val check = HeldTextCheck()
        val withoutRole = check.begin("no role")
        withoutRole()
        assertTrue("no role: nothing to find, the pop-up may name the phone role", check.isDone("no role"))
        // The texting role arrives: the old answer says nothing about it, also when repeated late.
        assertFalse(check.isDone(ROLE_HELD))
        val withRole = check.begin(ROLE_HELD)
        withoutRole()
        assertFalse(check.isDone(ROLE_HELD))
        withRole()
        assertTrue(check.isDone(ROLE_HELD))
        withoutRole()
        assertTrue("a late old answer does not undo it", check.isDone(ROLE_HELD))
    }

    @Test
    fun f_aBuildWithoutSimTextsDoesNotWait() {
        val holder = source("src/main/java/org/evensteven/phone/sms/CarrierSmsHistorySupport.kt")
        assertTrue(holder.contains("if (support == null) onHeldTextsChecked()"))
        val main = source("src/main/java/org/evensteven/phone/ui/MainActivity.kt")
        val effect = main.substringAfter("DisposableEffect(textsAgreed, smsRoleAction) {").substringBefore("onDispose")
        assertTrue(effect.contains("heldTextCheck.begin(textsAgreed to smsRoleAction)"))
        assertTrue(effect.contains("execute(checked)"))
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
            "heldTextsChecked = heldTextCheck.isDone(textsAgreed to smsRoleAction),",
            "consentOpen = shownRoleConsent.value != null,",
            "setupVisible = setup.visible,",
            "setupOwed = setup.owed,",
        ).forEach { assertTrue(it, wiring.contains(it)) }
        val opening = main.substringAfter("LaunchedEffect(mayExplain, heldRoles, heldRoleNoticeShown, heldRoleNoticeOpen) {")
        assertTrue(
            "the source of the texts is asked before it opens",
            opening.indexOf("HeldTextLive.state.first { it.waiting.isEmpty() }") in 0 until opening.indexOf("heldRoleNotice("),
        )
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
