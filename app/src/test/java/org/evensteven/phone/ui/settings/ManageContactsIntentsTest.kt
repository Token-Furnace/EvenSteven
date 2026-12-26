package org.evensteven.phone.ui.settings

import android.content.Intent
import android.provider.ContactsContract
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * #1382 Manage contacts repair contract.
 *
 * Production provides [manageContactsSpecs] in this package, returning exactly two
 * unscoped intents in order: MAIN + APP_CONTACTS, then typed VIEW of
 * ContactsContract.Contacts.CONTENT_URI as CONTENT_TYPE. No package/component
 * targeting is allowed. The settings sheet maps each spec to an Intent, checks
 * resolveActivity, attempts startActivity under runCatching, and stops on the
 * first success. AndroidManifest.xml must declare queries for MAIN + APP_CONTACTS
 * and VIEW + directory/contact MIME type so app-context resolution works on API 30+.
 *
 * Source pins use the established module-task working directory convention:
 * paths may resolve from the repository root or from app/.
 */
class ManageContactsIntentsTest {

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.first { it.exists() }.readText()
    }

    @Test
    fun specs_mainAppContactsFirst_thenTypedViewDirectory() {
        val specs = manageContactsSpecs()
        assertEquals(2, specs.size)

        assertEquals(Intent.ACTION_MAIN, specs[0].action)
        assertTrue(specs[0].categories.contains(Intent.CATEGORY_APP_CONTACTS))
        assertNull(specs[0].dataUri)
        assertNull(specs[0].type)

        assertEquals(Intent.ACTION_VIEW, specs[1].action)
        // This literal is the value of ContactsContract.Contacts.CONTENT_URI.
        assertEquals("content://com.android.contacts/contacts", specs[1].dataUri)
        assertEquals(ContactsContract.Contacts.CONTENT_TYPE, specs[1].type)

        val fieldNames = ManageContactsIntentSpec::class.java.declaredFields.map { it.name }.toSet()
        assertFalse("intent specs must not add package targeting", "packageName" in fieldNames || "package" in fieldNames)
        assertFalse("intent specs must not add component targeting", "component" in fieldNames || "componentName" in fieldNames)
    }

    @Test
    fun manifestQueriesDeclareAppContactsVisibility() {
        // ES120 0748: comment-only APP_CONTACTS/MIME text falsely passed substring pins.
        val document = DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(source("src/main/AndroidManifest.xml").let { org.xml.sax.InputSource(it.reader()) })
        val queries = document.getElementsByTagName("queries").item(0) as? Element
        assertTrue("manifest must contain <queries>", queries != null)

        val intents = mutableListOf<Element>()
        val children = queries!!.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child is Element && child.tagName == "intent") intents += child
        }

        fun values(intent: Element, childTag: String, attribute: String): Set<String> {
            val result = mutableSetOf<String>()
            val nodes = intent.childNodes
            for (i in 0 until nodes.length) {
                val child = nodes.item(i)
                if (child is Element && child.tagName == childTag) {
                    result += child.getAttribute(attribute)
                }
            }
            return result
        }

        assertTrue(
            "one queries intent must pair MAIN with APP_CONTACTS",
            intents.any { intent ->
                "android.intent.action.MAIN" in values(intent, "action", "android:name") &&
                    "android.intent.category.APP_CONTACTS" in values(intent, "category", "android:name")
            }
        )
        assertTrue(
            "one queries intent must pair VIEW with directory/contact MIME type",
            intents.any { intent ->
                "android.intent.action.VIEW" in values(intent, "action", "android:name") &&
                    "vnd.android.cursor.dir/contact" in values(intent, "data", "android:mimeType")
            }
        )
    }

    @Test
    fun sheetTriesSpecsInOrder() {
        val sheet = source("src/main/java/org/evensteven/phone/ui/settings/LinesAndSettingsSheet.kt")
        assertTrue("settings sheet must use the ordered specs", sheet.contains("manageContactsSpecs()"))
        assertFalse("settings sheet must not hardcode package targeting", sheet.contains("setPackage"))
    }
}
