package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Host-side fake-port wiring check for #1150: a bounded GIF overflow is refused before storing a row. */
class MmsGifTooLargeRefusalTest {
    @Test
    fun oversizedGifRefusalSurfacesPictureTooLargeBeforeRowCreation() {
        val source = listOf(
            File("src/main/java/org/evensteven/phone/sms/eligibility/MmsLive.kt"),
            File("app/src/main/java/org/evensteven/phone/sms/eligibility/MmsLive.kt"),
        ).first { it.exists() }.readText()
        val shrinkBranch = source.substringAfter("image?.let {").substringBefore("// Role check right before")
        val holder = listOf(
            File("src/main/java/org/evensteven/phone/sms/ProofCarrierSmsHistorySupport.kt"),
            File("app/src/main/java/org/evensteven/phone/sms/ProofCarrierSmsHistorySupport.kt"),
        ).first { it.exists() }.readText()
        val sendPicture = holder.substringAfter("override fun sendPicture(").substringBefore("override fun retryPictureSend(")

        assertTrue(source.contains("image/gif") && shrinkBranch.contains("picture_too_large"))
        assertTrue(shrinkBranch.contains("onRefusal?.invoke(\"picture_too_large\")"))
        assertTrue("the failure check precedes provider row creation", source.indexOf("onRefusal?.invoke") < source.indexOf("val row = synchronized(rowLock)"))
        assertTrue(sendPicture.contains("messages_mms_picture_too_large"))
        assertTrue(sendPicture.contains("MmsLive.send(") && sendPicture.contains("refusal = it"))
    }
}
