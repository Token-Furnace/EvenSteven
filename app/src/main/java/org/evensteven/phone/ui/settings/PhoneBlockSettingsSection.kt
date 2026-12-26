package org.evensteven.phone.ui.settings

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.R

/**
 * Public PhoneBlock entry point used for account creation / token settings.
 * Researched from public PhoneBlock material (see RESULT.md for the exact
 * supporting source URL). Opened via [LocalUriHandler.openUri]; [PHONEBLOCK_FALLBACK_URL]
 * is used when that open fails.
 */
internal const val PHONEBLOCK_TOKEN_SETTINGS_URL = "https://phoneblock.net/phoneblock/settings#createToken"

/** Safe public fallback (PhoneBlock login homepage) when the token-settings page cannot be opened. */
internal const val PHONEBLOCK_FALLBACK_URL = "https://phoneblock.net/phoneblock/"

/**
 * Result of a PhoneBlock token check. Names match the Worker A contract
 * values requested for issue #1365 (Ok / Invalid / Cleared). Worker A's
 * shared `PhoneBlockSetupState` contract file was not present in this
 * checkout, so this local enum is used by the UI and tests only; it can be
 * mapped to/from the real contract when it lands.
 */
internal enum class PhoneBlockCheckResult { OK, INVALID, CLEARED }

/** Local UI state for the PhoneBlock setup section (no storage/network). */
internal data class PhoneBlockUiState(
    val tokenInput: String = "",
    val checkResult: PhoneBlockCheckResult? = null,
)

/** Maps clipboard content to a pasted token. Trims surrounding whitespace; null becomes empty. */
internal fun phoneBlockTokenFromClipboard(text: CharSequence?): String =
    text?.toString()?.trim().orEmpty()

/** True when there is a non-blank token to check. */
internal fun canCheckPhoneBlockToken(token: String): Boolean = token.trim().isNotEmpty()

/** Clears the masked input and marks the setup as cleared/reset. */
internal fun clearedPhoneBlockUiState(): PhoneBlockUiState =
    PhoneBlockUiState(tokenInput = "", checkResult = PhoneBlockCheckResult.CLEARED)

/** Applies a check result. Cleared resets input; Ok/Invalid keep the masked input. */
internal fun phoneBlockStateAfterCheck(
    current: PhoneBlockUiState,
    result: PhoneBlockCheckResult,
): PhoneBlockUiState = when (result) {
    PhoneBlockCheckResult.CLEARED -> clearedPhoneBlockUiState()
    PhoneBlockCheckResult.OK, PhoneBlockCheckResult.INVALID -> current.copy(checkResult = result)
}

/** String resource for a check result, or null when no result is shown. */
internal fun phoneBlockCheckResultMessage(result: PhoneBlockCheckResult?): Int? = when (result) {
    PhoneBlockCheckResult.OK -> R.string.phoneblock_check_ok
    PhoneBlockCheckResult.INVALID -> R.string.phoneblock_check_invalid
    PhoneBlockCheckResult.CLEARED -> R.string.phoneblock_check_cleared
    null -> null
}

/**
 * PhoneBlock guided setup (#1365). Self-contained UI: guide + attribution,
 * masked token paste, open settings, optional check, and clear/reset. No
 * storage or network internals; the optional [onCheck] hook verifies the token
 * off the main thread and [onClear] removes the stored key after the UI reset,
 * for Worker A's contract wiring when present.
 */
@Composable
internal fun PhoneBlockSettingsSection(
    onCheck: ((String) -> PhoneBlockCheckResult)? = null,
    onClear: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val checkScope = rememberCoroutineScope()
    var state by remember { mutableStateOf(PhoneBlockUiState()) }

    Spacer(Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(Modifier.height(14.dp))

    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Rounded.Security,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        SettingsSectionHeader(title = stringResource(R.string.phoneblock_section_title))
    }
    Spacer(Modifier.height(8.dp))

    Text(
        text = stringResource(R.string.phoneblock_guide),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("phoneblock_guide"),
    )
    Spacer(Modifier.height(4.dp))
    Text(
        text = stringResource(R.string.phoneblock_attribution),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("phoneblock_attribution"),
    )
    Spacer(Modifier.height(8.dp))

    OutlinedTextField(
        value = state.tokenInput,
        onValueChange = { state = state.copy(tokenInput = it, checkResult = null) },
        label = { Text(stringResource(R.string.phoneblock_token_label)) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("phoneblock_token_input"),
    )
    Spacer(Modifier.height(8.dp))

    Row(Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clipText = clipboard.primaryClip
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)
                    ?.coerceToText(context)
                state = state.copy(
                    tokenInput = phoneBlockTokenFromClipboard(clipText),
                    checkResult = null,
                )
            },
            modifier = Modifier.testTag("phoneblock_paste"),
        ) {
            Text(stringResource(R.string.phoneblock_paste))
        }
        Spacer(Modifier.width(8.dp))
        TextButton(
            onClick = {
                val opened = runCatching { uriHandler.openUri(PHONEBLOCK_TOKEN_SETTINGS_URL) }.isSuccess
                if (!opened) {
                    runCatching { uriHandler.openUri(PHONEBLOCK_FALLBACK_URL) }
                }
            },
            modifier = Modifier.testTag("phoneblock_open_settings"),
        ) {
            Text(stringResource(R.string.phoneblock_open_settings))
        }
    }

    Row(Modifier.fillMaxWidth()) {
        if (onCheck != null) {
            val check = onCheck
            OutlinedButton(
                onClick = {
                    val token = state.tokenInput
                    checkScope.launch {
                        val result = withContext(Dispatchers.IO) { check(token) }
                        state = phoneBlockStateAfterCheck(state, result)
                    }
                },
                enabled = canCheckPhoneBlockToken(state.tokenInput),
                modifier = Modifier.testTag("phoneblock_check"),
            ) {
                Text(stringResource(R.string.phoneblock_check))
            }
            Spacer(Modifier.width(8.dp))
        }
        TextButton(
            onClick = {
                state = clearedPhoneBlockUiState()
                onClear?.invoke()
            },
            modifier = Modifier.testTag("phoneblock_clear"),
        ) {
            Text(stringResource(R.string.phoneblock_clear))
        }
    }

    val resultMessage = phoneBlockCheckResultMessage(state.checkResult)
    if (resultMessage != null) {
        val isError = state.checkResult == PhoneBlockCheckResult.INVALID
        Text(
            text = stringResource(resultMessage),
            style = MaterialTheme.typography.bodySmall,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(top = 4.dp)
                .testTag("phoneblock_check_result"),
        )
    }
}
