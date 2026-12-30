package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rule itself is tested in HiddenCallerAddressTest. A liblinphone Core cannot
 * be created in a host test, so this keeps the place that passes the host on.
 */
class LinphoneHiddenAddressWiringTest {
    @Test
    fun incomingCallReportsAHiddenFromHost() {
        val source = listOf(
            File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
            File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        ).first { it.exists() }.readText()
        val before = source.substringBefore("listener.onIncomingCall(")
        val call = source.substringAfter("listener.onIncomingCall(").substringBefore("\n                )\n")
        assertTrue(call.contains("addressHidden = HiddenCallerAddress.isAnonymousHost(remote?.domain)"))
        assertTrue(before.substringAfterLast("val remote = ").startsWith("call.remoteAddress"))
    }
}
