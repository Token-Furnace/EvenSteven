package org.evensteven.phone.push

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class PushHostRegistryTest {

    private class NoopHost : PushHost {
        override fun onNewEndpoint(token: String, endpoint: String) = Unit
        override fun onRegistrationFailed(token: String) = Unit
        override fun onUnregistered(token: String) = Unit
        override fun onMessage(payload: ByteArray) = Unit
    }

    @After
    fun tearDown() {
        PushHostRegistry.clear()
    }

    @Test
    fun tokenSupplierIsReadLazily() {
        var reads = 0
        PushHostRegistry.registerTokenSupplier {
            reads++
            "device-token"
        }
        assertEquals(0, reads)
        assertEquals("device-token", PushHostRegistry.currentToken())
        assertEquals(1, reads)
    }

    @Test
    fun tokenIsEmptyWithoutSupplier() {
        assertEquals("", PushHostRegistry.currentToken())
    }

    @Test
    fun clearRemovesTokenSupplier() {
        PushHostRegistry.registerTokenSupplier { "device-token" }
        PushHostRegistry.clear()
        assertEquals("", PushHostRegistry.currentToken())
    }

    @Test
    fun registerExposesCurrentHost() {
        val host = NoopHost()
        PushHostRegistry.register(host)
        assertSame(host, PushHostRegistry.current())
    }

    @Test
    fun registerReplacesPreviousHost() {
        val first = NoopHost()
        val second = NoopHost()
        PushHostRegistry.register(first)
        PushHostRegistry.register(second)
        assertSame(second, PushHostRegistry.current())
    }

    @Test
    fun unregisterRemovesOnlyTheMatchingHost() {
        val host = NoopHost()
        val other = NoopHost()
        PushHostRegistry.register(host)
        PushHostRegistry.unregister(other)
        assertSame(host, PushHostRegistry.current())
        PushHostRegistry.unregister(host)
        assertNull(PushHostRegistry.current())
    }

    @Test
    fun clearRemovesHost() {
        PushHostRegistry.register(NoopHost())
        PushHostRegistry.clear()
        assertNull(PushHostRegistry.current())
    }

    @Test
    fun startsEmpty() {
        assertEquals(null, PushHostRegistry.current())
    }
}
