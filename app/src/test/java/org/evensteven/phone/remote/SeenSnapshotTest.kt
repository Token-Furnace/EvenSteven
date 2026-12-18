package org.evensteven.phone.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeenSnapshotTest {

    @Test
    fun taggedNodeKeepsStableRefAndChildrenNest() {
        val raw = RawSeenNode(
            testTag = "incall_mute",
            role = "button",
            contentDescription = "Mute",
            toggleState = true,
            clickable = true,
            children = listOf(RawSeenNode(text = "Mute")),
        )
        val seen = raw.toSeenNode()
        assertEquals("incall_mute", seen.ref)
        assertTrue(seen.tested)
        assertEquals(true, seen.toggleState)
        assertEquals(true, seen.checked)
        assertTrue(seen.enabled)
        assertEquals("incall_mute/node[0]", seen.children.single().ref)
        assertFalse(seen.children.single().tested)
    }

    @Test
    fun untaggedRefsArePathBasedAndDisabledFlipsEnabled() {
        val raw = RawSeenNode(
            role = "switch",
            disabled = true,
            children = listOf(
                RawSeenNode(role = "node"),
                RawSeenNode(testTag = "inner", role = "button"),
            ),
        )
        val seen = raw.toSeenNode()
        assertEquals("switch[0]", seen.ref)
        assertFalse(seen.enabled)
        assertEquals("switch[0]/node[0]", seen.children[0].ref)
        assertEquals("inner", seen.children[1].ref)
    }

    @Test
    fun jsonEscapesQuotesNewlinesAndControlChars() {
        val snapshot = SeenSnapshot(
            screen = "dialer",
            route = null,
            dialogStack = listOf("dialpad"),
            callState = null,
            registrations = mapOf("acct\"1" to "reg\nistered"),
            exportedAtMs = 42L,
            root = RawSeenNode(
                testTag = "root",
                text = "tab\tsep\u0001",
                bounds = intArrayOf(0, 1, 2, 3),
            ).toSeenNode(),
        )
        val json = snapshot.toJson()
        assertTrue(json.contains("\"acct\\\"1\":\"reg\\nistered\""))
        assertTrue(json.contains("\"bounds\":[0,1,2,3]"))
        assertTrue(json.contains("\\u0001"))
        assertTrue(json.contains("\"route\":null"))
        assertTrue(json.contains("\"exportedAtMs\":42"))
    }

    @Test
    fun jsonOmitsAbsentOptionalFields() {
        val json = RawSeenNode(text = "hi").toSeenNode().let { node ->
            SeenSnapshot("s", "r", emptyList(), "ringing", emptyMap(), 7L, node).toJson()
        }
        assertFalse(json.contains("\"value\""))
        assertFalse(json.contains("\"toggleState\""))
        assertTrue(json.contains("\"callState\":\"ringing\""))
        assertTrue(json.contains("\"registrations\":{}"))
    }
}
