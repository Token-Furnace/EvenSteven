package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** #595 case 8: the peer hung up while the video prompt was open. */
class LinphoneVideoUpgrade595CTest {

    private val engine = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    @Test
    fun endPathClearsTheOpenVideoOffer() {
        val end = engine.substringAfter("Call.State.End, Call.State.Error -> {")
            .substringBefore("Call.State.Released -> {")
        assertTrue(
            "End/Error clears the offer so the screen does not keep it ~25 s",
            end.contains("emitVideoState(key, call, incomingVideoOffer = false)")
        )
        val released = engine.substringAfter("Call.State.Released -> {\n                storedKeyOf")
            .substringBefore("else -> Unit")
        assertTrue(
            "Released clears the offer too",
            released.contains("emitVideoState(key, call, incomingVideoOffer = false)")
        )
    }
}
