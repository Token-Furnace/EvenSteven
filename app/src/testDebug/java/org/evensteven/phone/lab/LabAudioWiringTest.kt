package org.evensteven.phone.lab

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** #845: source checks for the parts that need the SDK or the manifest merger. */
class LabAudioWiringTest {
    private fun read(path: String): String =
        listOf(File("../$path"), File(path)).first { it.exists() }.readText()

    private val engine = read("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")

    @Test
    fun `only a holder of DUMP can reach the lab receiver`() {
        val receiver = read("app/src/debug/AndroidManifest.xml")
            .substringAfter("android:name=\".lab.LabAudioReceiver\"").substringBefore(">")
        assertTrue(receiver.contains("android:permission=\"android.permission.DUMP\""))
    }

    @Test
    fun `an outgoing and an answered call both start with the microphone enabled`() {
        assertTrue(engine.contains("calls[key] = it\n                resetMicForNewCall(key)"))
        val answer = engine.substringAfter("override fun answer(key: String").substringBefore("params.isAudioEnabled")
        assertTrue(answer.contains("resetMicForNewCall(key)"))
    }

    @Test
    fun `the old recording is deleted before the SDK opens the file`() {
        val step = engine.substringAfter("LabAudioStep.RECORD_FILE -> config").substringBefore("core.setRecordFile(path)")
        assertTrue(step.contains("File(path).delete()"))
    }
}
