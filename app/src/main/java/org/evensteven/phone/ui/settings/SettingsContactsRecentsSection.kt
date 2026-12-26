package org.evensteven.phone.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContactPage
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.evensteven.phone.model.ContactListStyle
import org.evensteven.phone.R

/**
 * Settings section for "Contacts & recents" -> Contact list style.
 *
 * Provides a single choice: grouped by person (one row per person) or one row per number.
 * Applies immediately via onStyleChange; no save button, no restart note.
 */
@Composable
internal fun SettingsContactsRecentsSection(
    style: ContactListStyle,
    onStyleChange: (ContactListStyle) -> Unit,
    onManageContacts: () -> Unit,
    modifier: Modifier = Modifier
) {
    Spacer(Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(Modifier.height(14.dp))

    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Rounded.Person,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(8.dp))
        SettingsSectionHeader(title = stringResource(R.string.settings_contacts_recents_title))
    }
    Spacer(Modifier.height(8.dp))
    Text(
        text = stringResource(R.string.settings_contact_list_title),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(4.dp))

    val choices = buildList {
        add(ContactListStyle.GROUPED_BY_PERSON)
        add(ContactListStyle.ONE_PER_NUMBER)
    }

    for (choice in choices) {
        Row(
            modifier = Modifier
                .fillMaxWidth().heightIn(min = 48.dp)
                .clip(RoundedCornerShape(12.dp))
                .selectable(
                    selected = style == choice,
                    role = Role.RadioButton,
                    onClick = { onStyleChange(choice) }
                )
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = style == choice,
                onClick = null,
                modifier = Modifier.padding(12.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(
                    when (choice) {
                        ContactListStyle.GROUPED_BY_PERSON -> R.string.settings_contact_list_grouped
                        ContactListStyle.ONE_PER_NUMBER -> R.string.settings_contact_list_per_number
                    }
                ),
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }

    Spacer(Modifier.height(10.dp))

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onManageContacts)
            .testTag("settings_manage_contacts")
            .padding(vertical = 12.dp, horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Rounded.ContactPage,
            contentDescription = null,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = stringResource(R.string.settings_manage_contacts),
            style = MaterialTheme.typography.bodyMedium
        )
    }
}
