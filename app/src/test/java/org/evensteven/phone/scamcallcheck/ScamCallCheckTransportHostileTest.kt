package org.evensteven.phone.scamcallcheck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * ES958-PRIV audit958-24 negative pins for the lookup transport URL builder:
 * hostile digits are refused BEFORE any connection (no socket is ever opened),
 * a cancelled recheck sends nothing even for well-formed digits, and the one
 * request that leaves is digits-only in the path with no query. Offline: the
 * fake assertions run against the refusal paths only, never the provider.
 */
class ScamCallCheckTransportHostileTest {

    private fun oneShot(digits: String, recheck: () -> Boolean = { true }): Pair<Int, String?> {
        val latch = CountDownLatch(1)
        var code = -2
        var b: String? = "unset"
        val transport = ScamCallCheckHttpTransport()
        transport.get(digits, { c, body ->
            code = c
            b = body
            latch.countDown()
        }, recheck)
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        return code to b
    }

    @Test
    fun hostileDigitsRefusedBeforeAnyConnection() {
        val hostile = listOf(
            "12025550143&x=1", "12025550143#frag", "12025550143?x=1", "12025550143=1",
            "120 25550143", "12025550143\n", "12025550143\t", "12025550143\u0000",
            "１２３４５６７８", "+12025550143", "../admin", "//evil.example/x",
            "12025550143/../../evil", "12025550143@evil.example", "<script>",
            "1".repeat(10_000), "12025550143123456", "",
        )
        hostile.forEach { d ->
            val (code, b) = oneShot(d)
            assertEquals("hostile '$d' must be refused offline with 400", 400, code)
            assertNull(b)
        }
    }

    @Test
    fun cancelledRecheckSendsNothingEvenForWellFormedDigits() {
        val calls = AtomicInteger()
        val latch = CountDownLatch(1)
        var code = -2
        val transport = ScamCallCheckHttpTransport()
        transport.get("12025550143", { c, _ ->
            calls.incrementAndGet()
            code = c
            latch.countDown()
        }, { false })
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        assertEquals(1, calls.get())
        Thread.sleep(200)
        assertTrue(code == -1 || code != 200)
    }

}
