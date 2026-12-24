package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1102 wiring pins (source-order style of BluetoothPreselectWiringTest):
 * the Q.850 suppression verdict must read the race-free answered set
 * (marked at Connected/StreamsRunning independent of the encryption
 * Forward), and the locally-ended exclusion must stay gone — a
 * Q.850-derived code is never a peer final response, whoever hung up
 * first. The pure verdict itself is table-tested in
 * CallEndReasonTextTest (engine-linphone).
 */
class Q850ByeNormalWiringTest {

    private val engine: String = listOf(
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("app/src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt")
    ).first { it.exists() }.readText()

    @Test
    fun answeredMarking_independentOfForward_andGateReadsIt() {
        // Two add sites: Connected/StreamsRunning branch + settle timer.
        val adds = engine.split("q850AnsweredKeys.add(key)").size - 1
        assertTrue("expected >= 2 answered-marking sites (connected + settle), found $adds", adds >= 2)
        assertTrue(
            "the suppression gate must read the race-free answered set",
            engine.contains("answered = key in q850AnsweredKeys")
        )
        assertTrue(
            "answered set must be cleared at call end",
            engine.contains("q850AnsweredKeys.remove(key)")
        )
    }

    @Test
    fun locallyEndedExclusion_staysRemoved() {
        assertFalse(
            "locallyEndedKeys must not gate the Q.850 verdict anymore",
            engine.contains("locallyEndedKeys")
        )
    }
}
