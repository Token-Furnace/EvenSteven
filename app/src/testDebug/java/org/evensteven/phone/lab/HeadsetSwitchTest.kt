package org.evensteven.phone.lab

import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HeadsetSwitchTest {
    private val a = "AA:BB:CC:DD:EE:01"
    private val b = "AA:BB:CC:DD:EE:02"

    @Test
    fun `commands press the bluetooth or the phone button and never the loudspeaker`() {
        assertEquals(AudioRoute.BLUETOOTH, HeadsetSwitch.Command.parse("take")?.route)
        assertEquals(AudioRoute.EARPIECE, HeadsetSwitch.Command.parse("release")?.route)
        assertNull(HeadsetSwitch.Command.parse("status")!!.route)
        assertTrue(HeadsetSwitch.Command.entries.none { it.route == AudioRoute.SPEAKER })
    }

    @Test
    fun `unknown or missing command is not guessed`() {
        listOf(null, "", "TAKE", "speaker").forEach { assertNull(HeadsetSwitch.Command.parse(it)) }
    }

    @Test
    fun `the only headset is used without a mac`() {
        assertEquals(HeadsetSwitch.Pick.Device(a), HeadsetSwitch.pick(listOf(a), null))
        assertEquals(HeadsetSwitch.Pick.Device(a), HeadsetSwitch.pick(listOf(a), " "))
    }

    @Test
    fun `a mac selects among several in any letter case`() {
        assertEquals(HeadsetSwitch.Pick.Device(b), HeadsetSwitch.pick(listOf(a, b), b.lowercase()))
    }

    @Test
    fun `no headset, an unknown mac and several without a mac are refused`() {
        listOf(emptyList<String>() to null, listOf(a) to b, listOf(a, b) to null).forEach { (connected, mac) ->
            assertTrue("$connected $mac", HeadsetSwitch.pick(connected, mac) is HeadsetSwitch.Pick.Refused)
        }
    }

    @Test
    fun `only a call with audio to move is accepted`() {
        val live = setOf(
            CallPhase.DIALING, CallPhase.RINGING, CallPhase.CONNECTING, CallPhase.ACTIVE, CallPhase.ON_HOLD
        )
        CallPhase.entries.forEach { assertEquals(it.name, it in live, HeadsetSwitch.callRefusal(it) == null) }
        assertEquals("no live call (phase=none)", HeadsetSwitch.callRefusal(null))
    }

    @Test
    fun `a successful take reports the connected time`() {
        val json = JSONObject(
            HeadsetSwitchReply(
                "take", device = a, already = false, requestedMs = 3.2, changedMs = 181.4, totalMs = 181.9
            ).toJson()
        )
        assertTrue(json.getBoolean("ok"))
        assertFalse(json.getBoolean("already"))
        assertEquals(3.2, json.getDouble("requested_ms"), 0.0)
        assertEquals(181.4, json.getDouble("audio_connected_ms"), 0.0)
        assertEquals(181.9, json.getDouble("total_ms"), 0.0)
        assertFalse(json.has("audio_released_ms"))
        assertTrue(json.isNull("error"))
    }

    @Test
    fun `release has its own time field and a failure has none`() {
        val released = JSONObject(HeadsetSwitchReply("release", changedMs = 50.0).toJson())
        assertEquals(50.0, released.getDouble("audio_released_ms"), 0.0)
        assertFalse(released.has("audio_connected_ms"))

        val failed = JSONObject(HeadsetSwitchReply("take", requestedMs = 1.0, error = "timeout").toJson())
        assertFalse(failed.getBoolean("ok"))
        assertEquals("timeout", failed.getString("error"))
        assertFalse(failed.has("audio_connected_ms"))
    }

    @Test
    fun `nanoseconds become milliseconds with one decimal`() {
        assertEquals(12.3, HeadsetSwitch.millis(1_000_000L, 13_390_000L), 1e-9)
    }

    @Test
    fun `telemetry reports only what changed, including a value that went away`() {
        val before = mapOf("mode" to 3, "comm_device" to "earpiece", "sco" to false)
        assertEquals(before, HeadsetSwitch.changes(emptyMap(), before))
        assertEquals(emptyMap<String, Any?>(), HeadsetSwitch.changes(before, before.toMap()))
        assertEquals(
            mapOf("comm_device" to null, "sco" to true),
            HeadsetSwitch.changes(before, mapOf("mode" to 3, "comm_device" to null, "sco" to true))
        )
        assertEquals(mapOf("route" to null), HeadsetSwitch.changes(emptyMap(), mapOf("route" to null)))
    }

    @Test
    fun `a telemetry line has both clocks and no full mac`() {
        val text = HeadsetSwitch.eventJson(
            "state", "take", 5L, 7L, mapOf("play" to listOf("bt_sco"), "gone" to null, "who" to "on $a")
        )
        val json = JSONObject(text)
        assertEquals(5L, json.getLong("elapsed_ns"))
        assertEquals(7L, json.getLong("wall_ms"))
        assertEquals("bt_sco", json.getJSONArray("play").getString(0))
        assertTrue(json.isNull("gone"))
        assertEquals("on xx:xx:xx:xx:EE:01", json.getString("who"))
        assertFalse(text.contains(a))
    }

    @Test
    fun `the receiver is in the debug manifest only, behind DUMP and without an intent filter`() {
        val name = "HeadsetSwitchReceiver"
        val entry = read("app/src/debug/AndroidManifest.xml")
            .substringAfter("android:name=\".lab.$name\"", "").substringBefore(">")
        assertTrue(entry.contains("android:permission=\"android.permission.DUMP\""))
        assertTrue("self-closing, so no intent filter", entry.trimEnd().endsWith("/"))
        assertFalse(read("app/src/main/AndroidManifest.xml").contains(name))
        listOf("main", "release").forEach { set ->
            assertFalse(set, file("app/src/$set/java/org/evensteven/phone/lab/$name.kt").exists())
        }
    }

    private fun file(path: String) = File("../$path").takeIf { File("../settings.gradle.kts").exists() } ?: File(path)
    private fun read(path: String) = file(path).readText()
}
