package org.evensteven.phone.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1187: the pure unchanged-decision of the line-status notification dedupe.
 * identical fingerprint -> skip (true), any user-visible change -> post
 * (false), null previous (nothing posted yet) -> post.
 */
class StatusNotificationDedupeTest {

    private fun fp(
        channelId: String? = "evensteven_sip_status",
        title: String? = "EvenSteven SIP",
        text: String? = "SIP Online (1/1)",
        subText: String? = null,
        infoText: String? = null,
        smallIconResId: Int = 2130837504,
        ongoing: Boolean = true,
        category: String? = null,
        priority: Int = 0,
        defaults: Int = 0
    ): StatusNotificationFingerprint = StatusNotificationFingerprint(
        channelId = channelId,
        title = title,
        text = text,
        subText = subText,
        infoText = infoText,
        smallIconResId = smallIconResId,
        ongoing = ongoing,
        category = category,
        priority = priority,
        defaults = defaults
    )

    @Test
    fun identicalFingerprint_skipsTheRepost() {
        val previous = fp()
        assertTrue(
            "identical content must skip notify",
            statusNotificationUnchanged(previous, previous.copy())
        )
        assertTrue(
            "two independently built equal fingerprints must skip",
            statusNotificationUnchanged(fp(), fp())
        )
    }

    @Test
    fun titleChange_posts() {
        assertFalse(
            "title change must repost",
            statusNotificationUnchanged(fp(), fp(title = "EvenSteven SIP changed"))
        )
    }

    @Test
    fun textChange_posts() {
        assertFalse(
            "text change must repost",
            statusNotificationUnchanged(fp(), fp(text = "SIP Connected: 1 of 2"))
        )
    }

    @Test
    fun subtextChange_posts() {
        assertFalse(
            "subtext change must repost",
            statusNotificationUnchanged(fp(), fp(subText = "recording"))
        )
    }

    @Test
    fun channelChange_posts() {
        assertFalse(
            "channel change must repost",
            statusNotificationUnchanged(fp(), fp(channelId = "evensteven_sip_status_v2"))
        )
    }

    @Test
    fun nullPrevious_posts() {
        assertFalse(
            "null previous (first post after start) must repost",
            statusNotificationUnchanged(null, fp())
        )
    }
}
