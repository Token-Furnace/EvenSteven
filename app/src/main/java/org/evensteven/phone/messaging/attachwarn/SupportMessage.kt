package org.evensteven.phone.messaging.attachwarn

import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * PROVIDER-REJECT slice D + CORRECTION: the ready support message the user copies and pastes
 * into the provider's own customer portal. Plain text written as from the customer; the
 * user's own numbers are shown before copying and editable after pasting. INTERIM wording:
 * product-lead owns the exact text.
 */
fun buildSupportMessage(
    providerLabel: String,
    rowLabel: String,
    canonical: String,
    sizeBytes: Long,
    delivered: Int,
    attempts: Int,
    tested: String?,
    statuses: List<String>,
    providerMessageIds: List<String>,
    myNumber: String,
    otherNumber: String,
    nowUtc: OffsetDateTime = OffsetDateTime.now(ZoneOffset.UTC)
): String {
    val stamp = nowUtc.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'"))
    val ids = providerMessageIds.joinToString(", ")
    val statusLine = statuses.joinToString(", ")
    return buildString {
        appendLine("$providerLabel support — attachment delivery failures")
        append("What I did: sent an attachment of type $canonical ($rowLabel, ${sizeBytes} bytes) through $providerLabel messaging.")
        appendLine()
        appendLine("What I expected: it to arrive like text messages do.")
        append("What happened: EvenSteven's tests delivered it $delivered of $attempts times (tested ${tested ?: "unknown"}); provider statuses seen: ${statusLine.ifEmpty { "none recorded" }}.")
        appendLine()
        append("Exact error: ${statusLine.ifEmpty { "no error string recorded" }}.")
        appendLine()
        if (ids.isNotEmpty()) appendLine("Provider message ids from the tests: $ids.")
        appendLine("Attachment type: $canonical, size: ${sizeBytes} bytes.")
        appendLine("My number: $myNumber; recipient number: $otherNumber.")
        appendLine("Reported at $stamp.")
        appendLine("Open a support ticket in your $providerLabel customer portal and paste this.")
        append("Could you tell me why this kind of attachment is not delivered reliably, and enable it?")
    }
}

fun supportMessage(state: AttachWarnDialogState): String =
    buildSupportMessage(
        providerLabel = state.providerLabel,
        rowLabel = state.row.attachmentType,
        canonical = state.canonical,
        sizeBytes = state.sizeBytes,
        delivered = state.row.arrived,
        attempts = state.row.attempts,
        tested = state.row.lastTested,
        statuses = state.row.statusesSeen,
        providerMessageIds = state.row.providerMessageIds,
        myNumber = state.myNumber,
        otherNumber = state.otherNumber
    )
