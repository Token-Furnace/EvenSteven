package org.evensteven.phone.ui.messages

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.evensteven.phone.R
import org.evensteven.phone.messaging.ProviderMedia
import org.evensteven.phone.messaging.ProviderMediaStore
import org.evensteven.phone.messaging.ProviderSendPolicy
import java.io.ByteArrayOutputStream
import java.io.File

private const val MAX_SHOWN_PIXELS = 1280
private const val MAX_PICK_BYTES = 16 * 1024 * 1024

/** Pictures of a provider message; a picture that has not arrived says so, and tapping the bubble tries again. */
@Composable
internal fun ProviderPictures(items: List<ProviderMediaStore.Item>) {
    items.filter { it.isReady }.forEach { item ->
        val picture by produceState<ImageBitmap?>(null, item.file) {
            value = withContext(Dispatchers.IO) { decodeBounded(item.file) }
        }
        picture?.let {
            Image(
                it,
                stringResource(R.string.messages_mms_picture_description, it.width, it.height),
                Modifier.testTag("line_message_picture").widthIn(max = 240.dp),
            )
        }
    }
    if (remember(items) { items.any { !it.isReady } }) {
        Text(
            text = stringResource(R.string.messages_mms_tap_to_retry),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("line_message_picture_retry_hint"),
        )
    }
}

private fun decodeBounded(file: File): ImageBitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds, MAX_SHOWN_PIXELS) })?.asImageBitmap()
}.getOrNull()

private fun sampleSize(bounds: BitmapFactory.Options, maxSide: Int): Int {
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
    return sample
}

/**
 * The picked picture as it can be sent: unchanged when it already fits and
 * every phone can show it, else a smaller JPEG. Null when it cannot be read.
 * Off-main-thread only.
 */
internal fun readPictureForSending(context: Context, uri: Uri): ProviderMedia? = runCatching {
    // Bounded read: a hostile/huge pick must not allocate unbounded bytes before any cap check.
    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_PICK_BYTES) return@use null
            out.write(buf, 0, n)
        }
        out.toByteArray()
    } ?: return null
    val type = context.contentResolver.getType(uri).orEmpty()
    if (type in setOf("image/jpeg", "image/png", "image/gif") && bytes.size <= ProviderSendPolicy.MAX_MEDIA_BYTES) {
        return ProviderMedia(type, bytes)
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds, 2048) })
        ?: return null
    for (quality in intArrayOf(85, 70, 50, 30)) {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (out.size() <= ProviderSendPolicy.MAX_MEDIA_BYTES) return ProviderMedia("image/jpeg", out.toByteArray())
    }
    null
}.getOrNull()
