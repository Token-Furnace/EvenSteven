package org.evensteven.phone.telecom

import org.junit.Assert.*
import org.junit.Test

class InCallBindingTest {
    private data class Service(val name: String)
    private var cleanups = 0
    private val binding = InCallBinding<Service> { cleanups++ }

    @Test fun staleCallbacksAndDestructionCannotAffectReplacement() {
        val old = Service("cellular")
        val replacement = Service("cellular")
        binding.attach(old)
        binding.attach(replacement)
        assertEquals(1, cleanups)
        assertFalse(binding.owns(old))
        binding.detach(old)
        assertSame(replacement, binding.current)
        assertTrue(binding.owns(replacement))
        assertEquals(1, cleanups)
    }

    @Test fun repeatedLifecycleCallbacksCleanUpOnce() {
        val service = Service("cellular")
        binding.attach(service)
        binding.attach(service)
        assertEquals(0, cleanups)
        binding.detach(service)
        binding.detach(service)
        assertNull(binding.current)
        assertFalse(binding.owns(service))
        assertEquals(1, cleanups)
    }
}
