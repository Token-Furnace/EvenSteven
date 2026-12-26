package org.evensteven.phone.messaging.attachwarn

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import org.evensteven.phone.messaging.ProviderMedia

private const val MAX_PICK_BYTES_DETECT = 16 * 1024 * 1024

/**
 * PROVIDER-REJECT slice D trigger precision (#757 TRIGGER PRECISION + L71): the pick-moment check.
 * Detects type+size from CONTENT only and matches rows for THAT LINE's provider and route. The
 * size class is read AFTER conversion: the resize ladder's output (type/size after any conversion
 * the app does before sending, spec L71) drives the engine, not the raw picked bytes; audio has no
 * conversion and falls back to the picked bytes.
 */
class AttachWarnEngine(
    private val context: Context,
    private val routeOf: (String) -> String?
) {
    val table: AttachResultsTable = context.assets.open(ASSET).use { it.readBytes().decodeToString() }.let(::parseAttachTable)
    private val optOut = AttachWarnOptOut(context)

    fun check(
        account: org.evensteven.phone.model.SipAccount?,
        accountId: String,
        uri: Uri,
        today: String,
        converted: ProviderMedia? = null
    ): AttachWarnDialogState? {
        // Spec L71: the size class comes from the real byte count AFTER any
        // conversion the app does before sending — the resize ladder's output
        // (type/size) drives the engine, not the raw picked bytes.
        val bytes = converted?.bytes ?: readPickedBytes(context, uri) ?: return null
        val detected = detectAttachmentType(bytes)?.let(::canonicalType) ?: return null
        val providerId = lineProviderId(account) ?: return null
        val routeId = routeOf(accountId) ?: return null
        val row = warnDecision(table, providerId, routeId, detected, bytes.size.toLong(), { p, t, s -> optOut.optedOut(p, t, s) })
            ?: return null
        return AttachWarnDialogState(
            row = row,
            providerId = providerId,
            providerLabel = account?.preset?.brandName ?: providerId,
            canonical = detected,
            sizeBytes = bytes.size.toLong(),
            table = table,
            myNumber = account?.cleanUser ?: "",
            otherNumber = ""
        )
    }

    companion object {
        private const val ASSET = "provider_results.json"
    }
}

fun readPickedBytes(context: Context, uri: Uri): ByteArray? = runCatching {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_PICK_BYTES_DETECT) return@use null
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }
}.getOrNull()
