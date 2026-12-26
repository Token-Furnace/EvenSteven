package org.evensteven.phone.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1299 share address checks tightened: table test of sharedPictureAccepted.
 */
class SharedPictureAcceptedTest {

    private val own = "org.evensteven.phone"

    @Test
    fun ownCacheAccepted() {
        assertTrue(sharedPictureAccepted("content", "org.evensteven.phone.mmspdu", "/mms/share_picture_a.jpg", own))
        assertTrue(sharedPictureAccepted("CONTENT", "ORG.EVENSTEVEN.PHONE.MMSPDU", "/mms/share_picture_a.jpg", own))
    }

    @Test
    fun fileForeignAndNoSchemeRefused() {
        assertFalse(sharedPictureAccepted("file", "org.evensteven.phone.mmspdu", "/mms/share_picture_a.jpg", own))
        assertFalse(sharedPictureAccepted("content", "com.other.provider", "/mms/share_picture_a.jpg", own))
        assertFalse(sharedPictureAccepted(null, "org.evensteven.phone.mmspdu", "/mms/share_picture_a.jpg", own))
        assertFalse(sharedPictureAccepted("content", null, "/mms/share_picture_a.jpg", own))
    }

    @Test
    fun wrongAuthorityRefused() {
        assertFalse(sharedPictureAccepted("content", "org.evensteven.phone", "/mms/share_picture_a.jpg", own))
        assertFalse(sharedPictureAccepted("content", "org.evensteven.phone.mmspdu.evil", "/mms/share_picture_a.jpg", own))
        assertFalse(sharedPictureAccepted("content", "user@org.evensteven.phone.mmspdu", "/mms/share_picture_a.jpg", own))
        assertFalse(sharedPictureAccepted("content", "notevensteven.phone.mmspdu", "/mms/share_picture_a.jpg", own))
    }

    @Test
    fun wrongPathRefused() {
        assertFalse(sharedPictureAccepted("content", "org.evensteven.phone.mmspdu", "/mms/other.jpg", own))
        assertFalse(sharedPictureAccepted("content", "org.evensteven.phone.mmspdu", "/data/../mms/share_picture_a.jpg", own))
        assertFalse(sharedPictureAccepted("content", "org.evensteven.phone.mmspdu", "../mms/share_picture_a.jpg", own))
        assertFalse(sharedPictureAccepted("content", "org.evensteven.phone.mmspdu", null, own))
    }
}
