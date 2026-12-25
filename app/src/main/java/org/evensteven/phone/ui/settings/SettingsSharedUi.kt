package org.evensteven.phone.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Shared section primitives for the settings sheet. Narrow, stateless, immutable inputs only. */
@Composable
internal fun SettingsSectionHeader(title: String, modifier: Modifier = Modifier) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
    )
}

@Composable
internal fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    // Issue #489 slice A: stable remote-control ref when the call site tags this row.
    testTag: String? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // #1192: the Switch below is visual only (onCheckedChange = null), so
            // Material's 48dp minimum touch box is gone; keep the row's own
            // touch target at the touchable minimum.
            .heightIn(min = 48.dp)
            // #1192: one toggleable stop per row: the merged row node carries the
            // title/subtitle text, Role.Switch and the toggle state; the inner
            // Switch is visual only (onClick null semantics merge into the row).
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(vertical = 6.dp)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(10.dp))
        // Title/subtitle are merged into the toggleable row stop (#1192), so the
        // Switch itself needs no name and no semantics of its own: TalkBack reads
        // "<title> <subtitle>, switch, on/off" from the one row stop. The same
        // optional testTag is deliberately mirrored here: this is a registry
        // file, whose interactive sites must carry a tag even when visual-only
        // (untagged is not allowlistable there), and hosts look the row up by it.
        Switch(
            checked = checked,
            onCheckedChange = null,
            modifier = Modifier.then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
        )
    }
}

@Composable
internal fun SettingsFaqEntry(qRes: Int, aRes: Int) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = stringResource(qRes),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = stringResource(aRes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
