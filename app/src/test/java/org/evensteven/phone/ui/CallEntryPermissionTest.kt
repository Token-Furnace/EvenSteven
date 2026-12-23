package org.evensteven.phone.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element

/**
 * Who may start the call entry: only callers that hold CALL_PHONE. ACTION_DIAL stays open to all.
 *
 * Assertions are scoped per intent-filter, not unioned across an element's filters: every
 * ACTION_CALL filter of the call entry must carry the DEFAULT category, and across those
 * filters the tel/sip/sips schemes must all be present. Every component type that could
 * carry an ACTION_CALL filter (activity, alias, receiver, service, provider), and every
 * alias of the call entry whether or not it has a filter of its own, must require
 * CALL_PHONE from its caller — checked in the main manifest and in the debug overlay
 * merged into debug builds.
 */
class CallEntryPermissionTest {

    private val ns = "http://schemas.android.com/apk/res/android"
    private val callAction = "android.intent.action.CALL"
    private val dialAction = "android.intent.action.DIAL"
    private val defaultCategory = "android.intent.category.DEFAULT"
    private val callPhone = "android.permission.CALL_PHONE"
    private val callEntryName = ".ui.CallIntentActivity"
    private val callEntryFullName = "org.evensteven.phone.ui.CallIntentActivity"

    // Gradle unit tests run with the app module as the working directory; from the repo
    // root the same manifest sits under app/.
    private val mainManifest: File = listOf(
        File("src/main/AndroidManifest.xml"),
        File("app/src/main/AndroidManifest.xml")
    ).first { it.exists() }

    private fun parse(file: File): Document =
        DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(file)

    private val mainDoc: Document = parse(mainManifest)

    // Debug overlay (app/src/debug/AndroidManifest.xml), merged into debug builds only.
    private val debugDoc: Document? = mainManifest.toPath()
        .resolveSibling("../debug/AndroidManifest.xml").toFile()
        .takeIf { it.exists() }
        ?.let { parse(it) }

    private fun components(doc: Document, vararg tags: String): List<Element> =
        tags.flatMap { tag ->
            val nodes = doc.getElementsByTagName(tag)
            (0 until nodes.length).map { nodes.item(it) as Element }
        }

    private fun Element.childElements(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.values(tag: String, attribute: String): Set<String> =
        childElements(tag)
            .map { it.getAttributeNS(ns, attribute) }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun Element.filtersWithAction(action: String): List<Element> =
        childElements("intent-filter").filter { action in it.values("action", "name") }

    private fun Element.name(): String = getAttributeNS(ns, "name")

    private fun Element.permission(): String = getAttributeNS(ns, "permission")

    @Test
    fun everyCallEntry_requiresCallPhoneFromTheCaller() {
        val activities = components(mainDoc, "activity", "activity-alias")
        val entries = activities.filter { it.filtersWithAction(callAction).isNotEmpty() }
        assertEquals(
            listOf(callEntryName),
            entries.map { it.name() }
        )
        entries.forEach { entry ->
            assertEquals("true", entry.getAttributeNS(ns, "exported"))
            assertEquals(callPhone, entry.permission())
            val callFilters = entry.filtersWithAction(callAction)
            assertTrue(callFilters.isNotEmpty())
            callFilters.forEach { filter ->
                assertTrue(
                    "ACTION_CALL filter of ${entry.name()} needs the DEFAULT category " +
                        "for implicit intents to resolve to it",
                    defaultCategory in filter.values("category", "name")
                )
                assertTrue(
                    "ACTION_CALL filter of ${entry.name()} needs a data scheme",
                    filter.values("data", "scheme").isNotEmpty()
                )
            }
            assertEquals(
                setOf("tel", "sip", "sips"),
                callFilters.flatMap { it.values("data", "scheme") }.toSet()
            )
        }
    }

    @Test
    fun noOtherComponentCanStartACallWithoutCallPhone() {
        val componentTags = arrayOf("activity", "activity-alias", "receiver", "service", "provider")
        listOfNotNull(mainDoc, debugDoc).forEach { doc ->
            components(doc, *componentTags).forEach { component ->
                val target = component.getAttributeNS(ns, "targetActivity")
                val reachesCallEntry =
                    component.filtersWithAction(callAction).isNotEmpty() ||
                        target == callEntryName || target == callEntryFullName
                if (reachesCallEntry) {
                    assertEquals(
                        "${component.name()} can be started with ACTION_CALL; " +
                            "it must require CALL_PHONE from the caller",
                        callPhone,
                        component.permission()
                    )
                }
            }
        }
    }

    @Test
    fun appDeclaresCallPhoneForItsOwnPlacement() {
        // The app's own same-UID placement needs the permission declared (and granted at
        // runtime); a regression removing the declaration should fail here.
        val declared = components(mainDoc, "uses-permission").map { it.name() }
        assertTrue(callPhone in declared)
    }

    @Test
    fun dialEntry_staysOpenToCallersWithoutThePermission() {
        val activities = components(mainDoc, "activity", "activity-alias")
        val main = activities.single { it.name() == ".ui.MainActivity" }
        assertEquals("", main.permission())
        val dialFilters = main.filtersWithAction(dialAction)
        assertTrue(dialFilters.isNotEmpty())
        dialFilters.forEach { filter ->
            assertTrue(
                "ACTION_DIAL filter of .ui.MainActivity needs the DEFAULT category",
                defaultCategory in filter.values("category", "name")
            )
        }
        val schemes = dialFilters.flatMap { it.values("data", "scheme") }.toSet()
        assertTrue(schemes.containsAll(setOf("tel", "sip", "sips")))
    }
}
