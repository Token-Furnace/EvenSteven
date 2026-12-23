package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingCallUiVisibilityTest {
    @Test
    fun headsUpOnlyForIncomingWithoutCallScreen() {
        assertTrue(useHeadsUpCallChannel(isIncoming = true, callScreenVisible = false))
        assertFalse(useHeadsUpCallChannel(isIncoming = true, callScreenVisible = true))
        assertFalse(useHeadsUpCallChannel(isIncoming = false, callScreenVisible = false))
    }

    private val banner = IncomingBannerState()

    private fun place(id: String = "a", incoming: Boolean = true, visible: Boolean = false, dark: Boolean = false) =
        banner.place(id, isIncoming = incoming, callScreenVisible = visible, wouldReopenScreen = dark)

    private fun placed(headsUp: Boolean, cancelFirst: Boolean) =
        IncomingBannerState.Placement(headsUp, cancelFirst)

    @Test
    fun bannerIsTakenDownWhenTheCallScreenAppearsAndComesBackWhenItGoes() {
        assertEquals(placed(headsUp = true, cancelFirst = false), place())
        assertEquals(placed(headsUp = false, cancelFirst = true), place(visible = true))
        assertEquals(placed(headsUp = false, cancelFirst = false), place(visible = true))
        assertEquals(placed(headsUp = true, cancelFirst = true), place())
    }

    @Test
    fun aQuietCallStaysQuietWhileTheDisplayIsOffOrLocked() {
        place(visible = true)
        assertEquals(placed(headsUp = false, cancelFirst = false), place(dark = true))
        assertEquals(placed(headsUp = true, cancelFirst = true), place())
    }

    @Test
    fun aNewCallOnALockedPhoneRaisesItsBanner() {
        assertTrue(place(dark = true).headsUp)
        place(visible = true)
        assertTrue(place(id = "b", dark = true).headsUp)
    }

    @Test
    fun clearedForgetsThePostedNotification() {
        place(visible = true)
        banner.cleared()
        assertEquals(placed(headsUp = true, cancelFirst = false), place(dark = true))
    }

    // Posting needs Android services, so the wiring is pinned on the source.
    private fun mainSource(relative: String): String = listOf(
        File("src/main/java/org/evensteven/phone/$relative"),
        File("app/src/main/java/org/evensteven/phone/$relative")
    ).first { it.exists() }.readText()

    @Test
    fun sipNotificationFollowsTheCallScreen() {
        val post = mainSource("service/SipForegroundService.kt")
            .substringAfter("fun showIncomingCallNotification(").substringBefore("fun showOngoingCallNotification(")
        assertTrue(post.contains("if (banner.headsUp) CHANNEL_INCOMING_CALL else CHANNEL_ONGOING_CALL"))
        assertTrue(post.contains("if (banner.cancelFirst) nm.cancel(CALL_NOTIFICATION_ID)"))
        assertFalse("every builder uses the chosen channel", post.contains("Builder(context, CHANNEL_INCOMING_CALL)"))

        val coordinator = mainSource("service/UnifiedCallCoordinator.kt")
        assertTrue(coordinator.contains("IncomingCallUiVisibility.visible.collect { onCallScreenVisibility() }"))
        val repost = coordinator.substringAfter("private fun onCallScreenVisibility()").substringBefore("\n    }\n")
        val guard = repost.indexOf("info.phase != CallPhase.INCOMING")
        assertTrue("only a call that still rings is posted again", guard >= 0)
        assertTrue(guard < repost.indexOf("showIncomingCallNotification"))
    }
}
