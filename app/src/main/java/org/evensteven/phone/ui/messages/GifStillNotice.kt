package org.evensteven.phone.ui.messages

import android.content.Context
import android.net.Uri
import android.telephony.SmsManager
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * #1150: whether an attached animated GIF is too large for the SIM carrier
 * limit, so only a still picture would go. The arithmetic is the send path's
 * own: cap default 300,000 clamped to 50,000..1,000,000, minus 20,000 bytes
 * of headers and the text's UTF-8 bytes (MmsLive.kt:80/82).
 */
internal object GifStillNotice {
    private const val DEFAULT_CAP = 300_000
    private const val MIN_CAP = 50_000
    private const val MAX_CAP = 1_000_000
    private const val HEADER_RESERVE = 20_000

    /** Room left for the picture after the header reserve and the text, exactly the send path's room. */
    fun room(cap: Int, textBytes: Int): Int = cap - HEADER_RESERVE - textBytes

    /**
     * Pure decision: an image/gif of [bytes] does not fit the room the carrier
     * cap leaves after headers and text, so only a still picture can go.
     */
    fun stillOnly(declared: String?, bytes: Int, cap: Int, textBytes: Int): Boolean =
        declared == "image/gif" && bytes > room(cap, textBytes)

    private fun carrierConfig(context: Context, sub: Int): android.os.Bundle? = runCatching {
        SmsManager.getSmsManagerForSubscriptionId(sub)?.carrierConfigValues
    }.getOrNull()

    private fun cap(config: android.os.Bundle?): Int =
        config?.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, DEFAULT_CAP)?.coerceIn(MIN_CAP, MAX_CAP) ?: DEFAULT_CAP

    /**
     * Whether the picture at [uri] is a declared GIF the carrier limit cannot
     * carry as it is. Blocking: off the main thread only. The stream is read
     * bounded, it stops at room+1 bytes.
     */
    fun stillOnlyNow(context: Context, uri: String?, textBytes: Int, sub: Int): Boolean {
        val picture = uri?.takeIf { it.isNotBlank() } ?: return false
        val declared = context.contentResolver.getType(Uri.parse(picture)).orEmpty()
        if (declared != "image/gif") return false
        val r = room(cap(carrierConfig(context, sub)), textBytes)
        // Bounded: only whether the stream holds more than room bytes matters.
        var over = r < 0
        if (!over) {
            context.contentResolver.openInputStream(Uri.parse(picture))?.use { input ->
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

    /** [stillOnlyNow] off the main thread. */
    suspend fun stillOnly(context: Context, uri: String?, textBytes: Int, sub: Int): Boolean =
        withContext(Dispatchers.IO) { stillOnlyNow(context, uri, textBytes, sub) }
}
