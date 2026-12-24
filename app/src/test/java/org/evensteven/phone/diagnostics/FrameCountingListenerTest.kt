package org.evensteven.phone.diagnostics

import android.graphics.SurfaceTexture
import android.view.TextureView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #819: counting frames must not hide surface events from the SIP engine. */
class FrameCountingListenerTest {
    private val seen = mutableListOf<String>()
    private var frames = 0
    private val surface = SurfaceTexture(0)

    private val engine = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            seen += "available ${width}x$height"
        }
        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            seen += "size ${width}x$height"
        }
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            seen += "destroyed"
            return false
        }
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
            seen += "updated"
        }
    }

    @Test
    fun everyCallbackReachesTheEngineAndOnlyUpdatesCount() {
        val listener = FrameCountingListener(engine) { frames++ }
        listener.onSurfaceTextureAvailable(surface, 4, 3)
        listener.onSurfaceTextureSizeChanged(surface, 8, 6)
        listener.onSurfaceTextureUpdated(surface)
        // The engine decides who releases the surface.
        assertFalse(listener.onSurfaceTextureDestroyed(surface))
        assertEquals(listOf("available 4x3", "size 8x6", "updated", "destroyed"), seen)
        assertEquals(1, frames)
    }

    @Test
    fun countsWithoutAnEngineListener() {
        val listener = FrameCountingListener(null) { frames++ }
        listener.onSurfaceTextureUpdated(surface)
        assertTrue(listener.onSurfaceTextureDestroyed(surface))
        assertEquals(1, frames)
    }
}
