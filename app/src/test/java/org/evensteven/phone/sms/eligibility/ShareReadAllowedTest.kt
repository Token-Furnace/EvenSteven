package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareReadAllowedTest {
    private fun provider(authority: String = "example.files", exported: Boolean = true, guarded: Boolean = false) =
        ShareProvider(authority, exported, guarded)

    @Test
    fun aHandedOverPictureIsReadWhateverTheProvider() {
        assertTrue(shareReadAllowed(true, false, null))
        assertTrue(shareReadAllowed(true, false, provider(exported = false, guarded = true)))
        assertTrue(shareReadAllowed(true, false, provider("media")))
    }

    @Test
    fun aPictureTheSenderCanReadIsAllowed() {
        assertTrue(shareReadAllowed(false, true, provider(guarded = true)))
    }

    @Test
    fun aProviderOpenToEveryAppNeedsNoHandover() = assertTrue(shareReadAllowed(false, false, provider()))

    @Test
    fun withoutHandoverNothingElseIsRead() {
        assertFalse(shareReadAllowed(false, false, null))
        assertFalse(shareReadAllowed(false, false, provider(guarded = true)))
        assertFalse(shareReadAllowed(false, false, provider(exported = false)))
        assertFalse(shareReadAllowed(false, false, provider("media")))
    }

    @Test
    fun theCheckComesBeforeTheRead() {
        val copy = File("src/main/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt").readText()
            .substringAfter("private fun shareCachePicture(")
        val check = copy.indexOf("if (!shareReadAllowed(this, source)) return@runCatching null")
        assertTrue(check in 0 until copy.indexOf("contentResolver.openInputStream(source)"))
    }

    @Test
    fun android15AsksAboutTheSenderAndAnErrorIsANo() {
        val rule = File("src/main/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt").readText()
            .substringAfter("private fun shareReadAllowed(").substringBefore("val granted =")
        assertTrue(rule.contains("SDK_INT >= 35"))
        assertTrue(rule.contains("initialCaller.checkContentUriPermission(source, Intent.FLAG_GRANT_READ_URI_PERMISSION)"))
        assertTrue(rule.contains("getOrDefault(false)"))
    }
}
