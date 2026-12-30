package org.evensteven.phone.ui.messages

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.evensteven.phone.R
import org.evensteven.phone.messaging.ProviderMedia
import org.evensteven.phone.messaging.ProviderMediaStore
import org.evensteven.phone.messaging.ProviderSendPolicy
import java.io.ByteArrayOutputStream
import java.io.File

private const val MAX_SHOWN_PIXELS = 1280

/** One bubble with many pictures holds them all in memory: smaller there; the viewer still opens the large one. */
internal fun shownPixels(pictures: Int): Int = if (pictures > 4) MAX_SHOWN_PIXELS / 2 else MAX_SHOWN_PIXELS
private const val MAX_PICK_BYTES = 16 * 1024 * 1024

/** Pictures of a provider message. Ready ones open full-screen on tap; missing ones show progress + retry hint. */
@Composable
internal fun ProviderPictures(items: List<ProviderMediaStore.Item>) {
    var viewerFile by remember(items) { mutableStateOf<File?>(null) }
    items.filter { it.isReady }.forEach { item ->
        var decodeAttempted by remember(item.file) { mutableStateOf(false) }
        val picture by produceState<ImageBitmap?>(null, item.file) {
            val decoded = withContext(Dispatchers.IO) { decodeBounded(item.file) }
            value = decoded
            decodeAttempted = true
        }
        if (picture == null && decodeAttempted) {
            PictureUnavailableRow(Modifier.testTag("line_message_picture_unavailable"))
        } else {
            picture?.let { bmp ->
                Image(
                    bitmap = bmp,
                    contentDescription = stringResource(R.string.messages_mms_picture_description, bmp.width, bmp.height),
                    Modifier
                        .testTag("line_message_picture")
                        .widthIn(max = 240.dp)
                        .clickable { viewerFile = item.file },
                )
            }
        }
    }
    if (remember(items) { items.any { !it.isReady } }) {
        PicturePendingRow(Modifier.testTag("line_message_picture_retry_hint"))
    }
    viewerFile?.let { file -> PictureViewerDialog(file) { viewerFile = null } }
}

/** Full-screen viewer for a received picture file; decode is bounded (max side 2048). */
@Composable
internal fun PictureViewerDialog(file: File, onDismiss: () -> Unit) {
    val picture by produceState<ImageBitmap?>(null, file) {
        value = withContext(Dispatchers.IO) { decodeBounded(file, VIEWER_MAX_PIXELS) }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        androidx.compose.foundation.layout.Box(
            Modifier.fillMaxSize().padding(16.dp).clickable { onDismiss() },
            contentAlignment = Alignment.Center,
        ) {
            picture?.let {
                Image(
                    bitmap = it,
                    contentDescription = stringResource(R.string.messages_mms_picture_description, it.width, it.height),
                    Modifier.testTag("message_picture_viewer").fillMaxSize(),
                )
            }
        }
    }
}

/** Downloading/pending look: spinner + the existing tap-to-retry hint. */
@Composable
internal fun PicturePendingRow(modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(6.dp))
        Text(
            text = stringResource(R.string.messages_mms_tap_to_retry),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Unavailable look for a picture that cannot be decoded/shown. */
@Composable
internal fun PictureUnavailableRow(modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Rounded.BrokenImage,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = stringResource(R.string.messages_mms_picture_unavailable),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

/** Ids of the picture and video parts of the message "mms:<row>:<part>", in the order sent; empty when unreadable. */
internal suspend fun mediaParts(context: Context, messageId: String): List<Long> =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val row = messageId.removePrefix("mms:").substringBefore(':').toLongOrNull() ?: return@withContext emptyList()
        runCatching {
            context.contentResolver.query(
                Uri.parse("content://mms/part"), arrayOf("_id", "ct"), "mid=$row", null, "seq, _id",
            )?.use { q ->
                buildList { while (q.moveToNext()) if (isShownMedia(q.getString(1))) add(q.getLong(0)) }
            }
        }.getOrNull().orEmpty()
    }

internal fun isShownMedia(contentType: String?): Boolean =
    contentType != null && (contentType.startsWith("image/") || contentType.startsWith("video/"))

/** Content type (and part name) of one carrier MMS part row, off the main thread. */
internal suspend fun partInfo(context: Context, part: Long): Pair<String?, String?> =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
            context.contentResolver.query(
                android.net.Uri.parse("content://mms/part/$part"), arrayOf("ct", "name"), null, null, null,
            )?.use { q ->
                if (q.moveToFirst()) q.getString(0) to q.getString(1) else null to null
            } ?: (null to null)
        }.getOrDefault(null to null)
    }

/** A video part the app cannot decode as a picture: a clear attachment row that opens the video. */
@Composable
internal fun VideoAttachmentRow(part: Long, contentType: String, modifier: Modifier = Modifier) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Row(
        modifier.testTag("messages_mms_video_attachment").clickable { openVideoPart(ctx, part, contentType) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Rounded.Videocam,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = stringResource(R.string.messages_mms_attachment_placeholder),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Tap-to-open a video part through a VIEW intent; nothing else leaves. */
internal fun openVideoPart(context: Context, part: Long, contentType: String) {
    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
        setDataAndType(android.net.Uri.parse("content://mms/part/$part"), contentType)
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching { context.startActivity(intent) }.onFailure {
        android.widget.Toast.makeText(
            context, context.getString(R.string.report_no_app), android.widget.Toast.LENGTH_LONG,
        ).show()
    }
}

private const val VIEWER_MAX_PIXELS = 2048

private fun decodeBounded(file: File, maxSide: Int = MAX_SHOWN_PIXELS): ImageBitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds, maxSide) })?.asImageBitmap()
}.getOrNull()

/** Bounds-first sampled decode of a content:// picture part (carrier MMS), max side capped. */
internal fun decodeBoundedUri(context: Context, uri: Uri, maxSide: Int = MAX_SHOWN_PIXELS): ImageBitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds, maxSide) })
    }?.asImageBitmap()
}.getOrNull()

/** Viewer dialog for a carrier MMS picture part; re-decodes bounded at viewer size. */
@Composable
internal fun CarrierPictureViewerDialog(part: Long, onDismiss: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val uri = remember(part) { Uri.parse("content://mms/part/$part") }
    val picture by produceState<ImageBitmap?>(null, part) {
        value = withContext(Dispatchers.IO) { decodeBoundedUri(ctx, uri, VIEWER_MAX_PIXELS) }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        androidx.compose.foundation.layout.Box(
            Modifier.fillMaxSize().padding(16.dp).clickable { onDismiss() },
            contentAlignment = Alignment.Center,
        ) {
            picture?.let {
                Image(
                    bitmap = it,
                    contentDescription = stringResource(R.string.messages_mms_picture_description, it.width, it.height),
                    Modifier.testTag("message_picture_viewer_carrier").fillMaxSize(),
                )
            }
        }
    }
}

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
