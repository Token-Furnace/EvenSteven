package org.evensteven.phone.network

import java.io.IOException
import java.util.concurrent.Executor
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SipAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class TurnLoginSourceTest {
    private val hour = 3_600_000L
    private val line = SipAccount(
        id = "a",
        displayName = "a",
        username = "a",
        password = "",
        domain = "sip.example.test",
        mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY,
        turnRelayUsername = " https://login.example/v1/turn ",
        turnRelayPassword = "TOKEN_SENTINEL",
    )
    private var time = 0L
    private var fetches = 0
    private var failing = false
    private var told = 0
    private val waiting = ArrayDeque<Runnable>()
    private val source = TurnLoginSource(
        onNewLogin = { told++ },
        executor = Executor { waiting.add(it) },
        now = { time },
        fetch = {
            fetches++
            if (failing) throw IOException("down")
            TurnLogin("user$fetches", "pass", 4 * hour)
        },
    )

    private fun runFetches() { while (waiting.isNotEmpty()) waiting.removeFirst().run() }

    @Test fun `only an https address on a relayed line is a login service`() {
        assertEquals(TurnLoginService("https://login.example/v1/turn", "TOKEN_SENTINEL"), line.turnLoginService)
        assertNull(line.copy(turnRelayUsername = "alice").turnLoginService)
        assertNull(line.copy(turnRelayUsername = "http://login.example").turnLoginService)
        assertNull(line.copy(mediaRelayPolicy = MediaRelayPolicy.OFF).turnLoginService)
    }

    @Test fun `one fetch at a time, then the login is there and its lines are told`() {
        assertNull(source.current(line))
        assertNull(source.current(line.copy(id = "b")))
        assertEquals(1, waiting.size)
        runFetches()
        assertEquals("user1", source.current(line)?.username)
        assertEquals(1, told)
        assertEquals(1, fetches)
    }

    @Test fun `renews after a quarter of the lifetime and keeps the old login meanwhile`() {
        source.current(line); runFetches()
        time = hour - 1
        source.current(line); runFetches()
        assertEquals(1, fetches)
        time = hour
        assertEquals("user1", source.current(line)?.username)
        runFetches()
        assertEquals("user2", source.current(line)?.username)
    }

    @Test fun `a failing service is asked once a minute and an expired login is not used`() {
        source.current(line); runFetches()
        failing = true
        time = hour
        source.current(line); runFetches()
        source.current(line); runFetches()
        assertEquals(2, fetches)
        assertEquals("user1", source.current(line)?.username)
        time = 4 * hour
        assertNull(source.current(line))
        failing = false
        runFetches()
        assertEquals("user3", source.current(line)?.username)
    }

    @Test fun `incomplete answers are refused and nothing prints a secret`() {
        assertEquals(TurnLogin("u", "c", 4 * hour), parseTurnLogin("""{"username":"u","credential":"c","ttl":14400}"""))
        for (bad in listOf("", "[]", "{}", """{"username":"u","credential":"c"}""", """{"username":"u","ttl":14400}""")) {
            assertThrows(IOException::class.java) { parseTurnLogin(bad) }
        }
        assertFalse(line.turnLoginService.toString().contains("SENTINEL"))
        assertEquals("TurnLogin", TurnLogin("u", "SENTINEL", 1).toString())
        assertThrows(IOException::class.java) { fetchTurnLogin(TurnLoginService("http://login.example", "t")) }
    }
}
