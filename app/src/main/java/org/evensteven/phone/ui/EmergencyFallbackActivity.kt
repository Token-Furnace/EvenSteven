package org.evensteven.phone.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.TelecomManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.service.EmergencyFallbackUi

/**
 * Dialog-style surface for a refused or failed emergency call.
 *
 * Shows the coordinator's [org.evensteven.phone.service.UnifiedCallCoordinator.emergencyFallback]
 * state: the visible reason, and a button that opens the phone's own dialer
 * (the user presses Call there). This activity never places a call itself:
 * it uses ACTION_DIAL only, targeting the system dialer package first so a
 * device where EvenSteven is the default dialer does not reopen itself.
 */
class EmergencyFallbackActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val coordinator = EvenStevenApp.instance.callCoordinator
        setContent {
            MaterialTheme {
                val fallback by coordinator.emergencyFallback.collectAsState()
                LaunchedEffect(fallback) {
                    if (fallback == null) finish()
                }
                fallback?.let { fb ->
                    EmergencyFallbackDialog(
                        fallback = fb,
                        onOpenDialer = {
                            if (openSystemDialer(fb)) {
                                coordinator.consumeEmergencyFallback()
                                finish()
                            }
                        },
                        onDismiss = {
                            coordinator.consumeEmergencyFallback()
                            finish()
                        }
                    )
                }
            }
        }
    }

    /**
     * Opens the system dialer for [fallback]. Returns false (and toasts)
     * when no dialer can be opened, leaving this dialog up. Never ACTION_CALL.
     */
    private fun openSystemDialer(fallback: EmergencyFallbackUi): Boolean {
        val systemDialerPackage: String? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { getSystemService(TelecomManager::class.java)?.systemDialerPackage }
                    .getOrNull()
            } else {
                null
            }
        val opened = fallback.openDialer(systemDialerPackage) { action, number, target ->
            val intent = Intent(action, Uri.fromParts("tel", number, null))
            if (target != null) intent.setPackage(target)
            try {
                startActivity(intent)
                true
            } catch (e: ActivityNotFoundException) {
                false
            }
        }
        if (!opened) {
            Toast.makeText(this, R.string.emergency_fallback_toast_failed, Toast.LENGTH_LONG).show()
        }
        return opened
    }
}

/** Only a tap requests the dialer. The user still chooses whether to call there. */
internal fun EmergencyFallbackUi.openDialer(
    systemDialerPackage: String?,
    launch: (action: String, number: String, target: String?) -> Boolean
): Boolean {
    if (!systemDialerPackage.isNullOrBlank() && launch(Intent.ACTION_DIAL, number, systemDialerPackage)) {
        return true
    }
    return launch(Intent.ACTION_DIAL, number, null)
}

@Composable
private fun EmergencyFallbackDialog(
    fallback: EmergencyFallbackUi,
    onOpenDialer: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.emergency_fallback_title)) },
        text = {
            Column(modifier = Modifier.padding(top = 4.dp)) {
                Text(stringResource(R.string.emergency_fallback_reason, fallback.reason))
                fallback.triedPickedLineLabel?.let { label ->
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.emergency_fallback_tried_picked_line, label))
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onOpenDialer,
                modifier = Modifier.testTag("emergency_fallback_open_dialer_button")
            ) {
                Text(stringResource(R.string.emergency_fallback_open_dialer))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("emergency_fallback_close_button")
            ) {
                Text(stringResource(R.string.close))
            }
        }
    )
}
