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

class TurnLoginSourceFailureTest {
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
    private var failure: IOException = IOException("down")
    private var told = 0
    private val waiting = ArrayDeque<Runnable>()
    private val source = TurnLoginSource(
        onNewLogin = { told++ },
        executor = Executor { waiting.add(it) },
        now = { time },
        fetch = {
            fetches++
            if (failing) throw failure
            TurnLogin("user$fetches", "pass", 4 * hour)
        },
    )

    private fun runFetches() { while (waiting.isNotEmpty()) waiting.removeFirst().run() }

    @Test fun `a refused login fetch hands nothing to the bridge lines`() {
        time = 0L; fetches = 0; failing = true; told = 0
        failure = IOException("HTTP 302") // the shape fetchTurnLogin answers a refused 3xx with

        source.current(line)
        runFetches()

        assertEquals(0, told) // no login handed to the bridge lines
        assertNull(source.current(line)) // nothing valid yet
        assertEquals(1, fetches) // asked exactly once

        // inside the retry window the service is not asked again
        time = 30_000L
        source.current(line)
        runFetches()
        assertEquals(1, fetches)
        assertNull(source.current(line))
        assertEquals(0, told)
    }

    @Test fun `a refused login keeps the original login and retries once per window`() {
        time = 0L; fetches = 0; failing = false; told = 0
        failure = IOException("down")
        source.current(line); runFetches()
        assertEquals(1, told)
        assertEquals("user1", source.current(line)?.username)
        assertEquals(1, fetches)

        failing = true
        time = hour // renew point of the first login, still inside its 4-hour lifetime
        source.current(line) // the refusal window opens
        runFetches() // the fetch fails
        assertEquals(1, told) // a failure never tells the bridge lines
        assertEquals("user1", source.current(line)?.username) // the original login is kept
        assertEquals(2, fetches)

        // inside RETRY_MS no retry, even when asked twice
        time = hour + 30_000L
        source.current(line); source.current(line)
        runFetches()
        assertEquals(2, fetches)
        assertEquals(1, told)
        assertEquals("user1", source.current(line)?.username)

        // after RETRY_MS exactly one fetch per window, even when asked twice
        time = hour + 70_000L
        source.current(line); source.current(line)
        runFetches()
        assertEquals(3, fetches)
        assertEquals(1, told)
        assertEquals("user1", source.current(line)?.username)
    }

    @Test fun `expired login never handed to bridge while renewal in flight`() {
        time = 0L; fetches = 0; failing = false; told = 0
        source.current(line); runFetches()
        assertEquals(1, told)
        val running = source.current(line) // a running call keeps this login

        time = 5 * hour // past the 4-hour lifetime
        assertNull(source.current(line)) // expired is never handed, renewal scheduled in flight
        assertEquals(1, told) // the renewal has not landed yet: the bridge is not told
        assertEquals(1, fetches) // exactly one fetch scheduled
        assertNull(source.current(line)) // still expired, renewal still in flight: still nothing
        assertEquals(1, fetches) // ... and no second fetch
        assertEquals(1, told)

        runFetches() // the renewal lands
        assertEquals(2, told)
        assertEquals("user2", source.current(line)?.username)
        assertEquals("user1", running?.username) // the running call keeps its login
    }

    @Test fun `toString and exception messages never contain sensitive data`() {
        val service = TurnLoginService("https://login.example/v1/turn", "deviceToken123")
        assertEquals("TurnLoginService", service.toString())
        assertFalse("toString must not contain device token", service.toString().contains("deviceToken123"))
        assertFalse("toString must not contain url host", service.toString().contains("login.example"))
        assertFalse("line service toString must not contain the token", line.turnLoginService.toString().contains("TOKEN_SENTINEL"))

        val login = TurnLogin("username", "credential", 4 * hour)
        assertEquals("TurnLogin", login.toString())
        assertFalse("toString must not contain username", login.toString().contains("username"))
        assertFalse("toString must not contain credential", login.toString().contains("credential"))
        assertEquals("TurnLogin", TurnLogin("u", "TOKEN_SENTINEL", 4 * hour).toString())

        // refused answers: the message never holds the token or the answer body
        for (bad in listOf(
                "",
                "[]",
                "{}",
                "TOKEN_SENTINEL",
                """{"username":"u","credential":"c"}""",
                """{"username":"u","ttl":14400}""",
                """{"username":"TOKEN_SENTINEL","credential":"c","ttl":1}""",
        )) {
            val refused = assertThrows(IOException::class.java) { parseTurnLogin(bad) }
            assertFalse("bad answer must not hold the token", refused.message?.contains("TOKEN_SENTINEL") == true)
            if (bad.isNotEmpty()) {
                assertFalse("bad answer must not hold the answer body", refused.message?.contains(bad.take(8)) == true)
            }
        }
        // a scheme the service refuses throws before any network; the message holds no token
        val schemeRefused = assertThrows(IOException::class.java) { fetchTurnLogin(TurnLoginService("http://login.example", "TOKEN_SENTINEL")) }
        assertFalse("scheme refusal message must not hold the token", schemeRefused.message?.contains("TOKEN_SENTINEL") == true)
        assertFalse("scheme refusal message must not hold the host", schemeRefused.message?.contains("login.example") == true)
    }

    @Test fun `onNewLogin called only on success never on failure`() {
        time = 0L; fetches = 0; failing = false; told = 0
        failure = IOException("down")
        source.current(line); runFetches()
        assertEquals(1, told)

        failing = true
        time = hour // renew point, still inside the 4-hour lifetime
        source.current(line)
        runFetches() // refused: no onNewLogin
        assertEquals(1, told)
        assertEquals("user1", source.current(line)?.username)

        // inside RETRY_MS no retry
        time = hour + 30_000L
        source.current(line)
        runFetches()
        assertEquals(2, fetches)
        assertEquals(1, told)

        // after RETRY_MS exactly one fetch per window, still refused: still no onNewLogin
        time = hour + 70_000L
        source.current(line); source.current(line)
        runFetches()
        assertEquals(3, fetches) // exactly one fetch for the two asks of this window
        assertEquals(1, told)
        assertEquals("user1", source.current(line)?.username)

        // a success tells the bridge again
        failing = false
        time = hour + 140_000L
        source.current(line)
        runFetches()
        assertEquals(4, fetches)
        assertEquals(2, told)
        assertEquals("user4", source.current(line)?.username)
    }
}
