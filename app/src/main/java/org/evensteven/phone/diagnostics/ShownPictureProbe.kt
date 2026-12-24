package org.evensteven.phone.diagnostics

import android.graphics.Bitmap
import android.view.TextureView
import java.lang.ref.WeakReference
import org.evensteven.phone.sip.PictureFacts

/**
 * Looks at the other side's picture as this app draws it, to tell black and
 * never-changing from moving (#819).
 *
 * The app reads its own view, so FLAG_SECURE stays on and still blocks
 * screenshots, recordings and other apps. Each look is a 32 x 32 copy in memory
 * that is overwritten before [look] returns. Only [PictureFacts] leaves here.
 *
 * Main thread only, like every TextureView call.
 */
internal class ShownPictureProbe {
    private var view = WeakReference<TextureView>(null)
    private val pixels = IntArray(SIDE * SIDE)
    private var copy: Bitmap? = null

    /** Null when the other side's picture is not on screen. */
    fun attach(remote: Any?) {
        view = WeakReference(remote as? TextureView)
        if (remote == null) {
            copy?.recycle()
            copy = null
        }
    }

    val attached: Boolean get() = view.get()?.let { it.isAvailable && it.isShown } == true

    fun look(): PictureFacts? {
        val shown = view.get()?.takeIf { attached } ?: return null
        val target = copy ?: Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888).also { copy = it }
        return try {
            shown.getBitmap(target)
            target.getPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)
            PictureFacts.of(pixels)
        } catch (_: RuntimeException) {
            null // The surface went away between the check and the copy.
        } finally {
            pixels.fill(0)
            target.eraseColor(0)
        }
    }

    private companion object {
        const val SIDE = 32
    }
}
