package org.evensteven.phone.sms.eligibility

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1299 review gate: shareCachePicture must never open a Uri another app
 * passes in EXTRA_STREAM with our own rights. shareAuthorityAllowed decides
 * on the SAME decoded authority Android sees: user id stripped (part after
 * the last '@'), lower-case compare, never an authority belonging to our
 * package. No Robolectric in this project: decoded values are tested
 * directly (Uri.authority is already decoded by Android).
 */
class ShareUriAllowedTest {

    private val own = "org.evensteven.phone"

    @Test
    fun foreignAuthoritiesAreAllowed() {
        assertTrue(shareAuthorityAllowed("content", "com.other.provider", own))
        assertTrue(shareAuthorityAllowed("content", "media", own))
        assertTrue(shareAuthorityAllowed("CONTENT", "UPPER.PROVIDER", own))
        assertTrue(shareAuthorityAllowed("content", "notevensteven.phone.provider", own))
    }

    @Test
    fun schemesOtherThanContentAreRefused() {
        assertFalse(shareAuthorityAllowed("file", "com.other.provider", own))
        assertFalse(shareAuthorityAllowed("http", "com.other.provider", own))
        assertFalse(shareAuthorityAllowed("ftp", "com.other.provider", own))
        assertFalse(shareAuthorityAllowed(null, "com.other.provider", own))
        assertFalse(shareAuthorityAllowed("", "com.other.provider", own))
    }

    @Test
    fun ownAuthoritiesAreRefusedDecoded() {
        // bypass family: user id before '@' must not hide our authority
        assertFalse(shareAuthorityAllowed("content", "0@org.evensteven.phone.mmspdu", own))
        assertFalse(shareAuthorityAllowed("content", "user@org.evensteven.phone.mmspdu", own))
        assertFalse(shareAuthorityAllowed("content", "ORG.EVENSTEVEN.PHONE.mmspdu", own))
        assertFalse(shareAuthorityAllowed("content", "org.evensteven.phone", own))
        assertFalse(shareAuthorityAllowed("content", "org.evensteven.phone.extra.provider", own))
        assertFalse(shareAuthorityAllowed("content", "org.evensteven.phone.evil.provider", own))
        assertFalse(shareAuthorityAllowed("content", "org.evensteven.phone.mmspdu", own))
    }

    @Test
    fun emptyAndNullAuthoritiesAreRefused() {
        assertFalse(shareAuthorityAllowed("content", null, own))
        assertFalse(shareAuthorityAllowed("content", "", own))
        assertFalse(shareAuthorityAllowed("content", "@", own))
        assertFalse(shareAuthorityAllowed("content", "x@", own))
    }
}
