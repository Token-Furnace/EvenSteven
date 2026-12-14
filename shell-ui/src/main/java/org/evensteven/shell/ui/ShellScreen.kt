package org.evensteven.shell.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.ui.theme.EvenStevenTheme
import org.evensteven.shell.settings.ShellPreferences

/**
 * The launcher must work on a fresh install with no feature modules.
 * Keep platform permissions, phone roles and engine startup in the feature
 * that needs them. Changing appearance is available even before setup.
 */
@Composable
fun ShellScreen() {
    val context = LocalContext.current
    val preferences = remember(context) { ShellPreferences(context) }
    // The preference survives recreation. Keep only the live selection in Compose
    // so restoring an older screen cannot override a newer saved choice.
    var theme by remember(preferences) { mutableStateOf(preferences.themeMode) }

    EvenStevenTheme(themeMode = theme) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            // Paint edge to edge, but keep the controls clear of system bars.
            // Scroll on small screens and cap the reading width on tablets.
            Column(
                modifier = Modifier.safeDrawingPadding()
                    .wrapContentWidth()
                    .widthIn(max = 648.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    stringResource(R.string.shell_empty_title),
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { heading() }
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    stringResource(R.string.shell_empty_message),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(32.dp))
                HorizontalDivider()
                Spacer(Modifier.height(24.dp))
                Text(
                    stringResource(R.string.theme_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.align(Alignment.Start).semantics { heading() }
                )
                Spacer(Modifier.height(8.dp))
                ThemeOptions(theme) { choice ->
                    preferences.themeMode = choice
                    theme = choice
                }
            }
        }
    }
}

/** Each row is one accessible choice. The radio button only draws its state,
 * so TalkBack users encounter a single action and can tap anywhere in the row.
 */
@Composable
private fun ThemeOptions(selected: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (mode in ThemeMode.entries) {
            Row(
                modifier = Modifier.fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clip(MaterialTheme.shapes.small)
                    .selectable(
                        selected = mode == selected,
                        role = Role.RadioButton,
                        onClick = { onSelect(mode) }
                    )
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = mode == selected, onClick = null)
                Spacer(Modifier.size(12.dp))
                Text(stringResource(mode.label()), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

// Exhaustive so adding a mode requires choosing a translated label at compile time.
@StringRes
private fun ThemeMode.label() = when (this) {
    ThemeMode.SYSTEM -> R.string.theme_system
    ThemeMode.LIGHT -> R.string.theme_light
    ThemeMode.DARK -> R.string.theme_dark
    ThemeMode.OLED_BLACK -> R.string.theme_oled
}
