package org.evensteven.phone.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.messaging.LinePorts
import org.evensteven.phone.messaging.MailboxTopic
import org.evensteven.phone.messaging.NanpNumber
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam
import org.evensteven.phone.ui.seam.ProviderMessagesSeam
import org.evensteven.phone.ui.seam.SettingsSeam
import org.evensteven.phone.ui.seam.SipAccountSeam
import java.net.URI
import java.security.SecureRandom

/**
 * The voip.ms webhook mailbox of one line (#738): switch plus the ntfy
 * address to paste into the number's "SMS/MMS Webhook URL (3CX)" field.
 * Turning the switch on for a line without a topic generates a fresh
 * topic on the ntfy server configured in app settings, stores the full
 * address encrypted per line; a new address is read from its start
 * ([org.evensteven.phone.messaging.MailboxPlace]). Turning it off removes the topic.
 * It refuses to turn on when no text could arrive, and says so when that
 * becomes true later ([mailboxProblem]).
 * The topic is a secret: it is shown only here, never logged.
 */
@Composable
internal fun MailboxRow(
    account: SipAccount,
    eventsSink: EvenStevenEventSinkSeam,
    sipAccounts: SipAccountSeam,
    providerMessages: ProviderMessagesSeam,
    settings: SettingsSeam,
) {
    val context = LocalContext.current
    var topicUrl by remember(account.id) { mutableStateOf(sipAccounts.getNtfyTopicUrl(account.id)) }
    val title = stringResource(R.string.msgserver_title)
    val offText = stringResource(R.string.msgserver_off)
    val copyLabel = stringResource(R.string.ts_embedded_copy)
    val host = topicUrl?.let { runCatching { URI(it).host }.getOrNull().orEmpty() } ?: ""
    val revision by providerMessages.mailboxRevision.collectAsState()
    val problem = remember(account, revision) {
        mailboxProblem(
            did = sipAccounts.getVoipMsDid(account.id),
            user = account.cleanUser,
            sawOtherNumber = providerMessages.mailboxSawOtherNumber(account.id),
            mailboxGap = providerMessages.mailboxGap(account.id),
        )
    }
    val hasRelay = remember(account.id, revision) {
        // Mirror the service's own relay filter (EvenStevenApp relayOf): a
        // stored-but-unusable relay delivers nothing, so it must not
        // suppress the off warning (review D1).
        app.sipAccountRepository.getMessageRelays()[account.id]
            ?.takeIf { it.isUsable && account.enabled } != null
    }
    val onText = stringResource(R.string.msgserver_on, host)
    if (!isVoipMs(account.domain)) return

    fun say(text: Int) {
        val message = context.getString(text)
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        eventsSink.text(kind = "toast", text = message)
    }

    fun enable() {
        if (problem == R.string.mailbox_no_number) return say(problem)
        val server = settings.ntfyServerUrl()
        val address = MailboxTopic.url(server, MailboxTopic.newTopic(SecureRandom()))
            ?: return say(R.string.push_ntfy_server_hint) // not https
        if (!sipAccounts.setNtfyTopicUrl(account.id, address)) return
        topicUrl = address
        providerMessages.sourceChanged(account.id)
    }

    fun disable() {
        if (!sipAccounts.setNtfyTopicUrl(account.id, null)) return
        topicUrl = null
        providerMessages.sourceChanged(account.id)
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)) {
        SettingsSwitchRow(
            title = title,
            subtitle = if (topicUrl == null) offText else problem?.let { stringResource(it) } ?: onText,
            checked = topicUrl != null,
            onCheckedChange = { on -> if (on) enable() else disable() },
            testTag = "mailbox_switch",
        )
        if (mailboxOffWarning(topicUrl, hasRelay)) {
            // #1125: voip.ms files long texts and pictures as MMS and does
            // not send them over SIP; without the mailbox (or a relay) they
            // never arrive, so say so next to the switch that fixes it.
            Text(
                text = stringResource(R.string.mailbox_off_long_texts),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("mailbox_off_warning"),
            )
        }
        if (topicUrl != null) {
            SelectionContainer {
                Text(
                    text = topicUrl.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("mailbox_address"),
                )
            }
            TextButton(
                modifier = Modifier.testTag("mailbox_copy_button"),
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText(copyLabel, topicUrl.orEmpty()))
                },
            ) { Text(copyLabel) }
        }
    }
}

/** Why texts cannot arrive in the mailbox of this line, or did not; null when nothing is known to be wrong. */
@StringRes
internal fun mailboxProblem(
    did: String,
    user: String,
    sawOtherNumber: Boolean,
    mailboxGap: Boolean = false,
): Int? = when {
    NanpNumber.digits(LinePorts.lineNumber(did, user)) == null -> R.string.mailbox_no_number
    sawOtherNumber -> R.string.mailbox_other_number
    mailboxGap -> R.string.mailbox_gap_warning
    else -> null
}

/** True when the line has neither the mailbox nor a relay for its long texts and pictures (#1125). */
internal fun mailboxOffWarning(topicUrl: String?, hasRelay: Boolean): Boolean =
    topicUrl == null && !hasRelay
