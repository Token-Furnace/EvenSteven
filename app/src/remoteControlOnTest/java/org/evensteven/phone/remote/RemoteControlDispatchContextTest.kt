package org.evensteven.phone.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #489 P5: remote-dispatch marker semantics. Default is fail-closed
 * (`false`), the marker is `true` only inside [RemoteControlDispatchContext.withRemoteDispatch],
 * and every exit path (normal, exception, nested) restores the previous value.
 */
class RemoteControlDispatchContextTest {

    @Test
    fun defaultIsFalse() {
        assertFalse(RemoteControlDispatchContext.isRemoteDispatch())
    }

    @Test
    fun trueInsideBlock() {
        RemoteControlDispatchContext.withRemoteDispatch {
            assertTrue(RemoteControlDispatchContext.isRemoteDispatch())
        }
    }

    @Test
    fun restoredAfterBlock() {
        RemoteControlDispatchContext.withRemoteDispatch {
            assertTrue(RemoteControlDispatchContext.isRemoteDispatch())
        }
        assertFalse(RemoteControlDispatchContext.isRemoteDispatch())
    }

    @Test
    fun restoredAfterException() {
        assertThrows(IllegalStateException::class.java) {
            RemoteControlDispatchContext.withRemoteDispatch<Unit> {
                throw IllegalStateException("boom")
            }
        }
        assertFalse(RemoteControlDispatchContext.isRemoteDispatch())
    }

    @Test
    fun nestingRestoresEachEnclosingValue() {
        var afterInner: Boolean? = null
        RemoteControlDispatchContext.withRemoteDispatch {
            assertTrue(RemoteControlDispatchContext.isRemoteDispatch())
            RemoteControlDispatchContext.withRemoteDispatch {
                assertTrue(RemoteControlDispatchContext.isRemoteDispatch())
            }
            afterInner = RemoteControlDispatchContext.isRemoteDispatch()
        }
        assertTrue(afterInner!!)
        assertFalse(RemoteControlDispatchContext.isRemoteDispatch())
    }

    @Test
    fun nestedExceptionRestoresOuterTrue() {
        RemoteControlDispatchContext.withRemoteDispatch {
            assertThrows(IllegalArgumentException::class.java) {
                RemoteControlDispatchContext.withRemoteDispatch<Unit> {
                    throw IllegalArgumentException("inner")
                }
            }
            assertTrue(RemoteControlDispatchContext.isRemoteDispatch())
        }
        assertFalse(RemoteControlDispatchContext.isRemoteDispatch())
    }
}
