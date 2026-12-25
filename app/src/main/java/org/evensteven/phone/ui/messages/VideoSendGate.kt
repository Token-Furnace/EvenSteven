package org.evensteven.phone.ui.messages

import android.content.Context
import android.net.Uri
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * #1151: whether an attached video is too large for the SIM carrier limit,
 * so it cannot go out byte-identical at all (a video is never re-encoded
 * into a still). The arithmetic is the send path's own: cap default
 * 300,000 clamped to 50,000..1,000,000, minus 20,000 bytes of headers and
 * the text's UTF-8 bytes (MmsLive.kt:80/82).
 */
internal object VideoSendGate {
    private const val DEFAULT_CAP = 300_000
    private const val MIN_CAP = 50_000
    private const val MAX_CAP = 1_000_000
    private const val HEADER_RESERVE = 20_000

    /** Room left for the video after the header reserve and the text, exactly the send path's room. */
    fun room(cap: Int, textBytes: Int): Int = cap - HEADER_RESERVE - textBytes

    /**
     * Pure decision: a video of [bytes] does not fit the room the carrier cap
     * leaves after headers and text, so nothing can be sent.
     */
    fun overLimit(declared: String?, bytes: Int, cap: Int, textBytes: Int): Boolean =
        declared?.startsWith("video/") == true && bytes > room(cap, textBytes)

    private fun cap(context: Context, sub: Int): Int =
        CarrierMessageSizeCap.load(context.classLoader)?.capBytes(context, sub)
            ?.coerceIn(MIN_CAP, MAX_CAP) ?: DEFAULT_CAP

    /**
     * Whether the video at [uri] exceeds the carrier limit. Blocking: off the
     * main thread only. The stream is read bounded, it stops at room+1 bytes.
     */
    fun tooLargeNow(context: Context, uri: String?, textBytes: Int, sub: Int): Boolean {
        val video = uri?.takeIf { it.isNotBlank() } ?: return false
        val declared = context.contentResolver.getType(Uri.parse(video)).orEmpty()
        if (!declared.startsWith("video/")) return false
        val r = room(cap(context, sub), textBytes)
        var over = r < 0
        if (!over) {
            context.contentResolver.openInputStream(Uri.parse(video))?.use { input ->
                val buf = ByteArray(8192)
                var total = 0L
                while (!over) {
                    val want = min(buf.size.toLong(), r + 1L - total).toInt()
                    if (want <= 0) { over = true; break }
                    val n = input.read(buf, 0, want)
                    if (n < 0) break
                    total += n
                    if (total > r) over = true
                }
            }
        }
        return over
    }

    /** [tooLargeNow] off the main thread. */
    suspend fun tooLarge(context: Context, uri: String?, textBytes: Int, sub: Int): Boolean =
        withContext(Dispatchers.IO) { tooLargeNow(context, uri, textBytes, sub) }
}
