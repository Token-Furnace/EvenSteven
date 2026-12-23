package org.evensteven.phone.messaging.attachwarn

import org.evensteven.phone.ui.components.ProviderIssue

/**
 * PROVIDER-REJECT finish-integration: the attachwarn popups' "Contact <provider>
 * support" / "Copy support message" actions host the consolidated
 * ProviderIssueSheet (ui/components/ProviderIssue.kt) with the ready support
 * message as the sheet's box text: the sheet's copy button puts exactly the
 * shown text on the clipboard byte-for-byte (Toast provider_issue_copied), so
 * the copy contract is the consolidated component's own.
 */
fun attachWarnIssue(state: AttachWarnDialogState, supportMessage: String): ProviderIssue {
    val row = state.row
    return ProviderIssue(
        id = row.id,
        provider = row.provider,
        whereShows = emptyList(),
        plainText = row.plainText?.takeIf { it.isNotBlank() }
            ?: "${row.provider} delivered ${row.arrived} of ${row.attempts} ${row.attachmentType} attachments in our tests.",
        exactWords = row.exactWords.filter { it.isNotBlank() }.ifEmpty { row.statusesSeen },
        supportMessage = supportMessage,
        resultsPageAnchor = row.resultsPageAnchor,
        triggerWhen = row.triggerWhen.orEmpty(),
        fallbackNote = row.fallbackNote.orEmpty()
    )
}
