package org.evensteven.phone.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.push.PushConfigHelper
import org.evensteven.phone.push.PushWakeChoice

/** Immutable snapshot for the wake-choice section; no repository or runtime types. */
internal data class PushWakeChoiceState(
    val selected: PushWakeChoice,
    val distributorLabel: String,
    val unifiedPushEndpoint: String,
    val ntfyServerUrl: String,
    val ntfyTopic: String,
    val runtimeConnected: Boolean,
    val runtimeDetail: String,
    val googleAvailable: Boolean,
    val sipRegisteredAccounts: Int,
    val lastWakeAtMs: Long
)

internal enum class PushWakeChoiceStatus { ACTIVE, READY, NEEDS_SETUP, UNAVAILABLE }

internal fun pushWakeChoiceStatus(
    choice: PushWakeChoice,
    state: PushWakeChoiceState
): PushWakeChoiceStatus = when (choice) {
    PushWakeChoice.ALWAYS_ON ->
        if (state.selected == PushWakeChoice.ALWAYS_ON) {
            PushWakeChoiceStatus.ACTIVE
        } else {
            PushWakeChoiceStatus.READY
        }
    PushWakeChoice.UNIFIED_PUSH -> when {
        state.distributorLabel.isBlank() -> PushWakeChoiceStatus.UNAVAILABLE
        state.unifiedPushEndpoint.isBlank() -> PushWakeChoiceStatus.NEEDS_SETUP
        else -> PushWakeChoiceStatus.READY
    }
    PushWakeChoice.NTFY -> when {
        PushConfigHelper.buildDirectNtfyEndpoint(state.ntfyServerUrl, state.ntfyTopic).isBlank() ->
            PushWakeChoiceStatus.NEEDS_SETUP
        state.runtimeConnected -> PushWakeChoiceStatus.ACTIVE
        else -> PushWakeChoiceStatus.READY
    }
    PushWakeChoice.GOOGLE ->
        if (state.googleAvailable) {
            PushWakeChoiceStatus.READY
        } else {
            PushWakeChoiceStatus.UNAVAILABLE
        }
}

internal enum class PushWakeFallback { NO_DISTRIBUTOR, NTFY_NOT_CONFIGURED, GOOGLE_UNAVAILABLE }

/** Visible fallback reason for the SELECTED choice; null = no notice. Never silent. */
internal fun pushWakeFallback(
    choice: PushWakeChoice,
    state: PushWakeChoiceState
): PushWakeFallback? = when (choice) {
    PushWakeChoice.ALWAYS_ON -> null
    PushWakeChoice.UNIFIED_PUSH ->
        if (state.distributorLabel.isBlank()) {
            PushWakeFallback.NO_DISTRIBUTOR
        } else {
            null
        }
    PushWakeChoice.NTFY ->
        if (PushConfigHelper.buildDirectNtfyEndpoint(state.ntfyServerUrl, state.ntfyTopic).isBlank()) {
            PushWakeFallback.NTFY_NOT_CONFIGURED
        } else {
            null
        }
    PushWakeChoice.GOOGLE ->
        if (!state.googleAvailable) {
            PushWakeFallback.GOOGLE_UNAVAILABLE
        } else {
            null
        }
}

@Composable
internal fun PushWakeChoiceSection(
    state: PushWakeChoiceState,
    onSelect: (PushWakeChoice) -> Unit,
    onConfigure: () -> Unit,
    onTest: () -> Unit
) {
    val initialLastWakeAtMs = remember { state.lastWakeAtMs }
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.push_wake_choice_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            val choices = buildList {
                add(PushWakeChoice.ALWAYS_ON)
                add(PushWakeChoice.UNIFIED_PUSH)
                add(PushWakeChoice.NTFY)
                if (state.googleAvailable) {
                    add(PushWakeChoice.GOOGLE)
                }
            }
            for (choice in choices) {
                val titleText = when (choice) {
                    PushWakeChoice.ALWAYS_ON -> stringResource(R.string.push_wake_choice_always_on)
                    PushWakeChoice.UNIFIED_PUSH -> stringResource(R.string.push_distributor_label)
                    PushWakeChoice.NTFY -> stringResource(R.string.push_wake_choice_ntfy)
                    PushWakeChoice.GOOGLE -> stringResource(R.string.push_wake_choice_google)
                }
                val requirementText = when (choice) {
                    PushWakeChoice.ALWAYS_ON ->
                        stringResource(R.string.push_wake_choice_always_on_req)
                    PushWakeChoice.UNIFIED_PUSH ->
                        stringResource(R.string.push_wake_choice_unified_req)
                    PushWakeChoice.NTFY ->
                        stringResource(R.string.push_wake_choice_ntfy_req)
                    PushWakeChoice.GOOGLE ->
                        stringResource(R.string.push_wake_choice_google_req)
                }
                val status = pushWakeChoiceStatus(choice, state)
                val statusText = when (status) {
                    PushWakeChoiceStatus.ACTIVE -> stringResource(R.string.push_wake_state_active)
                    PushWakeChoiceStatus.READY -> stringResource(R.string.push_wake_state_ready)
                    PushWakeChoiceStatus.NEEDS_SETUP ->
                        stringResource(R.string.push_wake_state_needs_setup)
                    PushWakeChoiceStatus.UNAVAILABLE ->
                        stringResource(R.string.push_wake_state_unavailable)
                }
                val detailText: String? = when (choice) {
                    PushWakeChoice.ALWAYS_ON ->
                        if (state.sipRegisteredAccounts > 0) {
                            stringResource(
                                R.string.push_wake_state_always_on_lines,
                                state.sipRegisteredAccounts
                            )
                        } else {
                            stringResource(R.string.push_wake_state_no_sip_lines)
                        }
                    PushWakeChoice.UNIFIED_PUSH ->
                        if (state.distributorLabel.isNotBlank()) {
                            state.distributorLabel
                        } else {
                            stringResource(R.string.push_wake_state_no_distributor)
                        }
                    PushWakeChoice.NTFY -> {
                        val endpoint = PushConfigHelper.buildDirectNtfyEndpoint(
                            state.ntfyServerUrl,
                            state.ntfyTopic
                        )
                        if (endpoint.isNotBlank()) {
                            endpoint
                        } else {
                            stringResource(R.string.push_wake_state_no_ntfy_config)
                        }
                    }
                    PushWakeChoice.GOOGLE -> null
                }
                val stateLineText = if (detailText == null) {
                    statusText
                } else {
                    "$statusText • $detailText"
                }
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(
                            selected = state.selected == choice,
                            role = Role.RadioButton,
                            onClick = { onSelect(choice) }
                        ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = state.selected == choice, onClick = null, modifier = Modifier.padding(12.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = titleText,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = requirementText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stateLineText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            val fallback = pushWakeFallback(state.selected, state)
            if (fallback != null) {
                val fallbackText = when (fallback) {
                    PushWakeFallback.NO_DISTRIBUTOR ->
                        stringResource(R.string.push_wake_fallback_no_distributor)
                    PushWakeFallback.NTFY_NOT_CONFIGURED ->
                        stringResource(R.string.push_wake_fallback_ntfy)
                    PushWakeFallback.GOOGLE_UNAVAILABLE ->
                        stringResource(R.string.push_wake_fallback_google)
                }
                Text(
                    text = fallbackText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(onClick = onConfigure) {
                    Text(stringResource(R.string.push_wake_configure))
                }
                TextButton(onClick = onTest) {
                    Text(stringResource(R.string.push_test_wake))
                }
            }
            Text(
                text = stringResource(R.string.push_wake_test_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = if (state.lastWakeAtMs > initialLastWakeAtMs) {
                    stringResource(R.string.push_wake_test_seen)
                } else {
                    stringResource(R.string.push_wake_test_not_seen)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
