package org.evensteven.phone.voicemail

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class VoicemailManifestTest {
    private val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File("src/main/AndroidManifest.xml"))

    private fun elements(tag: String): List<Element> {
        val nodes = document.getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun component(tag: String, name: String) =
        elements(tag).single { it.getAttribute("android:name") == name }

    @Test
    fun bothWaysInAreOffUntilTheUserTurnsVoicemailOn() {
        for ((tag, name) in listOf(
            "service" to ".voicemail.CarrierVoicemailService",
            "receiver" to ".voicemail.CarrierDataTextReceiver",
        )) {
            assertEquals(name, "false", component(tag, name).getAttribute("android:enabled"))
        }
    }

    @Test
    fun onlyTheSystemCanReachThem() {
        assertEquals(
            "android.permission.BIND_VISUAL_VOICEMAIL_SERVICE",
            component("service", ".voicemail.CarrierVoicemailService").getAttribute("android:permission"),
        )
        assertEquals(
            "android.permission.BROADCAST_SMS",
            component("receiver", ".voicemail.CarrierDataTextReceiver").getAttribute("android:permission"),
        )
        assertEquals("false", component("activity", ".voicemail.VoicemailActivity").getAttribute("android:exported"))
    }

    /**
     * Where Samsung's voicemail app is installed it takes the carrier's replies, so the offer has to
     * be hidden there. Android 11 and later only shows another package to an app that names it.
     */
    @Test
    fun samsungsVoicemailAppsAreVisibleToThePresenceCheck() {
        val queried = elements("queries").flatMap { queries ->
            val packages = queries.getElementsByTagName("package")
            (0 until packages.length).map { (packages.item(it) as Element).getAttribute("android:name") }
        }
        assertTrue("$queried", queried.containsAll(listOf("com.samsung.vvm", "com.samsung.vvm.se")))
    }

    @Test
    fun playManifestDoesNotRequestChangeNetworkState() {
        val permissions = elements("uses-permission").map { it.getAttribute("android:name") }
        assertTrue("CHANGE_NETWORK_STATE is not needed by the voicemail path",
            "android.permission.CHANGE_NETWORK_STATE" !in permissions)
    }
}
