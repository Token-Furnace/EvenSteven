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
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.diagnostics.EvenStevenEvents
import org.evensteven.phone.messaging.LinePorts
import org.evensteven.phone.messaging.MailboxTopic
import org.evensteven.phone.messaging.NanpNumber
import org.evensteven.phone.messaging.NtfyMailboxPort
import org.evensteven.phone.model.SipAccount
import java.net.URI
import java.security.SecureRandom

/**
 * The voip.ms webhook mailbox of one line (#738): switch plus the ntfy
 * address to paste into the number's "SMS/MMS Webhook URL (3CX)" field.
 * Turning the switch on for a line without a topic generates a fresh
 * topic on the ntfy server configured in app settings, stores the full
 * address encrypted per line and clears the mailbox cursor so the
 * first fetch starts at `since=all`. Turning it off removes the topic.
 * It refuses to turn on when no text could arrive, and says so when that
 * becomes true later ([mailboxProblem]).
 * The topic is a secret: it is shown only here, never logged.
 */
@Composable
internal fun MailboxRow(account: SipAccount) {
    val app = EvenStevenApp.instance
    val context = LocalContext.current
    var topicUrl by remember(account.id) { mutableStateOf(app.sipAccountRepository.getNtfyTopicUrl(account.id)) }
    val title = stringResource(R.string.msgserver_title)
    val offText = stringResource(R.string.msgserver_off)
    val copyLabel = stringResource(R.string.ts_embedded_copy)
    val host = topicUrl?.let { runCatching { URI(it).host }.getOrNull().orEmpty() } ?: ""
    val revision by app.providerMessages.mailboxRevision.collectAsState()
    val problem = remember(account, revision) {
        mailboxProblem(
            did = app.sipAccountRepository.getVoipMsDid(account.id),
            user = account.cleanUser,
            sawOtherNumber = app.providerMessages.mailboxSawOtherNumber(account.id),
        )
    }
    val onText = stringResource(R.string.msgserver_on, host)
    if (!isVoipMs(account.domain)) return

    fun say(text: Int) {
        val message = context.getString(text)
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        EvenStevenEvents.text(kind = "toast", text = message)
    }

    fun enable() {
        if (problem == R.string.mailbox_no_number) return say(problem)
        val server = app.settingsRepository.current.pushNtfyServerUrl
        val address = MailboxTopic.url(server, MailboxTopic.newTopic(SecureRandom()))
            ?: return say(R.string.push_ntfy_server_hint) // not https
        if (!app.sipAccountRepository.setNtfyTopicUrl(account.id, address)) return
        app.voipMessageRepository.saveProviderCursor(account.id, NtfyMailboxPort.CURSOR_SCOPE, "")
        topicUrl = address
        app.providerMessages.sourceChanged(account.id)
    }

    fun disable() {
        if (!app.sipAccountRepository.setNtfyTopicUrl(account.id, null)) return
        topicUrl = null
        app.providerMessages.sourceChanged(account.id)
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)) {
        SettingsSwitchRow(
            title = title,
            subtitle = if (topicUrl == null) offText else problem?.let { stringResource(it) } ?: onText,
            checked = topicUrl != null,
            onCheckedChange = { on -> if (on) enable() else disable() },
            testTag = "mailbox_switch",
        )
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
internal fun mailboxProblem(did: String, user: String, sawOtherNumber: Boolean): Int? = when {
    NanpNumber.digits(LinePorts.lineNumber(did, user)) == null -> R.string.mailbox_no_number
    sawOtherNumber -> R.string.mailbox_other_number
    else -> null
}
