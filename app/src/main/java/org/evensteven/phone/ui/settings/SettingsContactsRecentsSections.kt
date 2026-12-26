package org.evensteven.phone.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import org.evensteven.phone.R
import org.evensteven.phone.model.ContactsRecentsDisplaySettings
import org.evensteven.phone.model.GroupRepeatCalls

internal data class ContactsRecentsSectionState(val display: ContactsRecentsDisplaySettings)

@Composable
internal fun ContactsRecentsSettingsSection(
    state: ContactsRecentsSectionState,
    onSetGroupRepeatCalls: (GroupRepeatCalls) -> Unit
) {
    Spacer(Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(Modifier.height(14.dp))
    Column(Modifier.testTag("settings_contacts_recents_section")) {
        SettingsSectionHeader(stringResource(R.string.contacts_recents_section_title))
        Spacer(Modifier.height(10.dp))
        Text(
            text = stringResource(R.string.group_repeat_calls_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = stringResource(R.string.group_repeat_calls_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(4.dp))
        listOf(
            GroupRepeatCalls.ON to R.string.access_state_on to "settings_group_repeat_calls_on",
            GroupRepeatCalls.OFF to R.string.access_state_off to "settings_group_repeat_calls_off"
        ).forEach { (choiceAndLabel, tag) ->
            val (choice, label) = choiceAndLabel
            val selected = state.display.groupRepeatCalls == choice
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .selectable(selected = selected, role = Role.RadioButton, onClick = { onSetGroupRepeatCalls(choice) })
                    .testTag(tag)
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = selected, onClick = null, modifier = Modifier.padding(12.dp))
                Spacer(Modifier.width(6.dp))
                Text(text = stringResource(label), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
