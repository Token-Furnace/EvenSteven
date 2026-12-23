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
                            if (openSystemDialer(fb.number)) {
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
     * Opens the system dialer on [phoneNumber]. Returns false (and toasts)
     * when no dialer can be opened, leaving this dialog up. Never ACTION_CALL.
     */
    private fun openSystemDialer(phoneNumber: String): Boolean {
        val uri = Uri.fromParts("tel", phoneNumber, null)
        val systemDialerPackage: String? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { getSystemService(TelecomManager::class.java)?.systemDialerPackage }
                    .getOrNull()
            } else {
                null
            }
        val targeted = Intent(Intent.ACTION_DIAL, uri).apply {
            if (!systemDialerPackage.isNullOrBlank()) setPackage(systemDialerPackage)
        }
        try {
            startActivity(targeted)
            return true
        } catch (e: ActivityNotFoundException) {
            // No (working) targeted dialer: plain ACTION_DIAL as fallback.
        }
        return try {
            startActivity(Intent(Intent.ACTION_DIAL, uri))
            true
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.emergency_fallback_toast_failed, Toast.LENGTH_LONG).show()
            false
        }
    }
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
