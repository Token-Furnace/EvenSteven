package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenedSipDeclineWiringTest {
    private val source = listOf("src", "app/src")
        .map { File("$it/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt") }
        .first { it.exists() }.readText()

    /** RFC 3261 section 21.6.2: a 603 would also stop the other phones on the same number. */
    @Test fun `a screened SIP call is answered busy here`() {
        val blocked = source.substringAfter("if (step is SipIncomingStep.Refuse) {").substringBefore("callLogRepository.addSipCallRecord(")
        assertTrue(blocked, blocked.contains("engine?.decline(callKey, busy = true)"))
    }
}
