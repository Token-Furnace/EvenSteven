package org.evensteven.phone.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** Who may start the call entry: only callers that hold CALL_PHONE. ACTION_DIAL stays open to all. */
class CallEntryPermissionTest {

    private val ns = "http://schemas.android.com/apk/res/android"

    private val activities: List<Element> = listOf(
        File("src/main/AndroidManifest.xml"),
        File("app/src/main/AndroidManifest.xml")
    ).first { it.exists() }.let { file ->
        val doc = DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(file)
        listOf("activity", "activity-alias").flatMap { tag ->
            val nodes = doc.getElementsByTagName(tag)
            (0 until nodes.length).map { nodes.item(it) as Element }
        }
    }

    private fun Element.values(tag: String, attribute: String): Set<String> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length)
            .map { (nodes.item(it) as Element).getAttributeNS(ns, attribute) }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    @Test
    fun everyCallEntry_requiresCallPhoneFromTheCaller() {
        val entries = activities.filter {
            "android.intent.action.CALL" in it.values("action", "name")
        }
        assertEquals(
            listOf(".ui.CallIntentActivity"),
            entries.map { it.getAttributeNS(ns, "name") }
        )
        entries.forEach {
            assertEquals("true", it.getAttributeNS(ns, "exported"))
            assertEquals("android.permission.CALL_PHONE", it.getAttributeNS(ns, "permission"))
            assertEquals(setOf("tel", "sip", "sips"), it.values("data", "scheme"))
        }
    }

    @Test
    fun dialEntry_staysOpenToCallersWithoutThePermission() {
        val main = activities.single { it.getAttributeNS(ns, "name") == ".ui.MainActivity" }
        assertEquals("", main.getAttributeNS(ns, "permission"))
        assertTrue("android.intent.action.DIAL" in main.values("action", "name"))
        assertTrue(main.values("data", "scheme").containsAll(setOf("tel", "sip", "sips")))
    }
}
