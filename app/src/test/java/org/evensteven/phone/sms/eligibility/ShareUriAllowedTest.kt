package org.evensteven.phone.sms.eligibility

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1299 review gate: shareCachePicture must never open a Uri another app
 * passes in EXTRA_STREAM with our own rights. shareUriAllowed accepts only
 * scheme content and refuses authorities that belong to our package.
 */
class ShareUriAllowedTest {

    @Test
    fun contentFromAnotherAppIsAllowed() {
        assertTrue(shareUriAllowed("content://com.other.provider/pictures/1", "org.evensteven.phone"))
        assertTrue(shareUriAllowed("content://media/external/images/42", "org.evensteven.phone"))
        assertTrue(shareUriAllowed("CONTENT://UPPER.PROVIDER/x", "org.evensteven.phone"))
        assertTrue(shareUriAllowed("content://com.other.provider", "org.evensteven.phone"))
    }

    @Test
    fun fileAndNoSchemeAreRefused() {
        assertFalse(shareUriAllowed("file:///data/user/0/org.evensteven.phone/files/secret", "org.evensteven.phone"))
        assertFalse(shareUriAllowed("/data/user/0/org.evensteven.phone/files/secret", "org.evensteven.phone"))
        assertFalse(shareUriAllowed("http://example.invalid/pic", "org.evensteven.phone"))
        assertFalse(shareUriAllowed("", "org.evensteven.phone"))
    }

    @Test
    fun ownAuthoritiesAreRefused() {
        assertFalse(shareUriAllowed("content://org.evensteven.phone.mmspdu/share_picture_x.jpg", "org.evensteven.phone"))
        assertFalse(shareUriAllowed("content://ORG.EVENSTEVEN.PHONE.mmspdu/x", "org.evensteven.phone"))
        assertFalse(shareUriAllowed("content://org.evensteven.phone/shared", "org.evensteven.phone"))
        assertFalse(shareUriAllowed("content://org.evensteven.phone.extra.provider/x", "org.evensteven.phone"))
        // Per spec: refuse applicationId and applicationId.* exactly — an
        // authority starting with our package name plus dot matches the
        // applicationId.* rule even if another package owns it.
        assertFalse(shareUriAllowed("content://org.evensteven.phone.evil.provider/x", "org.evensteven.phone"))
        assertTrue(shareUriAllowed("content://notevensteven.phone.provider/x", "org.evensteven.phone"))
    }

    @Test
    fun upperCaseFileSchemeRefused() {
        assertFalse(shareUriAllowed("FILE:///data/secret", "org.evensteven.phone"))
        assertFalse(shareUriAllowed("Content://org.evensteven.phone.mmspdu/x", "org.evensteven.phone"))
    }
}
