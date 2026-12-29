package org.evensteven.phone.voicemail

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R

/**
 * Help before the first setup on a Samsung phone (#1621), where Samsung's own voicemail app may take
 * the carrier's reply. It only reads: nothing here sends a text or changes the setup.
 */
@Composable
internal fun SetupGuideScreen(voicemail: VisualVoicemail, subId: Int, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val app = EvenStevenApp.instance
    var samsung by remember { mutableStateOf(voicemail.samsungVoicemail()) }
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        IconButton(onClose, Modifier.testTag("vvm_guide_close")) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.spam_list_back))
        }
        Text(
            stringResource(R.string.vvm_guide_title),
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            stringResource(
                when (samsung) {
                    SamsungVoicemailState.INSTALLED -> R.string.vvm_guide_samsung_present
                    SamsungVoicemailState.ABSENT -> R.string.vvm_guide_samsung_absent
                    SamsungVoicemailState.UNKNOWN -> R.string.vvm_guide_samsung_unknown
                },
            ),
            Modifier.testTag("vvm_guide_state").semantics { liveRegion = LiveRegionMode.Polite },
        )
        remember(samsung) { voicemail.samsungVoicemailIntent() }?.let { open ->
            OutlinedButton({ runCatching { context.startActivity(open) } }, Modifier.testTag("vvm_guide_open")) {
                Text(stringResource(R.string.vvm_guide_open))
            }
        }
        val line = remember { app.simRepository.inventory.value.bindings.firstOrNull { it.subscriptionId == subId } }
        val number = remember { app.messageWaitingIndicator.voiceMailNumber(subId) }
        if (line != null && !number.isNullOrBlank()) {
            val name = stringResource(R.string.history_voicemail)
            OutlinedButton(
                { app.callCoordinator.placeCall(number, line.descriptor.id, name) },
                Modifier.testTag("vvm_guide_call"),
            ) { Text(stringResource(R.string.vvm_guide_call)) }
        }
        OutlinedButton({ samsung = voicemail.samsungVoicemail() }, Modifier.testTag("vvm_guide_check")) {
            Text(stringResource(R.string.vvm_guide_check))
        }
        Section(R.string.vvm_guide_finish_title, R.string.vvm_guide_finish_line, R.string.vvm_guide_finish_notice, R.string.vvm_guide_finish_encryption, R.string.vvm_guide_finish_check)
        Section(R.string.vvm_guide_waiting_title, R.string.vvm_guide_waiting_text)
    }
}

@Composable
private fun Section(@StringRes title: Int, @StringRes vararg lines: Int) {
    Text(stringResource(title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    lines.forEach { Text(stringResource(it)) }
}
