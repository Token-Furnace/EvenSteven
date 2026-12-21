package org.evensteven.phone.simcap

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.simcap.captions.CaptionLine
import org.evensteven.phone.simcap.captions.Speaker

/** One-line user-facing text for a status; the consent indicator reads [CaptionStatus.indicatorOn]. */
fun CaptionStatus.label(): String = when (this) {
    CaptionStatus.Off -> "Off"
    CaptionStatus.Idle -> "Ready: captions start when a SIM call is answered"
    CaptionStatus.Connecting -> "Starting call transcription..."
    is CaptionStatus.Capturing -> "Transcribing this call on this phone"
    is CaptionStatus.Silent -> "Transcribing, but the call audio is silent (Wi-Fi Calling or blocked source?)"
    is CaptionStatus.Failed -> "Captions unavailable: $reason"
}

/** Settings card: switch (off by default), pairing, status. Debug-only features live here, not in a second build. */
@Composable
fun SimCaptionSettingsCard(rt: SimCaptionRuntime = EvenStevenApp.instance.simCaptions) {
    val status by rt.status.collectAsState()
    var enabled by remember { mutableStateOf(rt.isEnabled()) }
    var keeper by remember { mutableStateOf(rt.isKeeperEnabled()) }
    var port by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf(if (rt.isPaired()) "Paired with this phone's adb" else "Not paired") }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row {
            Column(Modifier.weight(1f)) {
                Text("Live captions of SIM calls (experimental)", style = MaterialTheme.typography.titleSmall)
                Text("Transcribes both sides on this phone. Uses this phone's own Wireless debugging; nothing leaves the phone and no audio is saved. Tell the other party: laws on transcribing calls differ.",
                    style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = enabled, onCheckedChange = { enabled = it; rt.setEnabled(it) })
        }
        if (enabled) {
            Text(status.label(), style = MaterialTheme.typography.bodySmall)
            Text(msg, style = MaterialTheme.typography.bodySmall)
            Text("Developer options > Wireless debugging > Pair device with pairing code: enter the port and code shown there.",
                style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(port, { port = it.filter(Char::isDigit) }, label = { Text("Pairing port") }, singleLine = true, modifier = Modifier.weight(1f))
                OutlinedTextField(code, { code = it.filter(Char::isDigit) }, label = { Text("Code") }, singleLine = true, modifier = Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    msg = "Pairing..."
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { rt.pairNow(port.toIntOrNull() ?: 0, code) }
                        msg = r.fold({ "Paired" }, { "Pairing failed: ${it.message}" })
                    }
                }, enabled = port.isNotEmpty() && code.length == 6) { Text("Pair") }
                TextButton(onClick = { rt.forgetPairing(); msg = "Pairing forgotten" }) { Text("Forget pairing") }
            }
            var model by remember { mutableStateOf(if (rt.modelStore.isInstalled()) "Speech model installed" else "Speech model not downloaded (78 MB, fetched once from huggingface.co)") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(model, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                Button(onClick = {
                    model = "Downloading..."
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { rt.downloadModel { b -> model = "Downloading ${b / 1_000_000} MB" } }
                        model = r.fold({ "Speech model installed" }, { "Download failed: ${it.message}" })
                    }
                }, enabled = !rt.modelStore.isInstalled()) { Text("Download") }
            }
            Row {
                Column(Modifier.weight(1f)) {
                    Text("Re-enable Wireless debugging automatically", style = MaterialTheme.typography.titleSmall)
                    Text(if (rt.canWriteSecure()) "WRITE_SECURE_SETTINGS granted" else "Needs one-time: adb shell pm grant org.evensteven.phone android.permission.WRITE_SECURE_SETTINGS",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = keeper, onCheckedChange = { keeper = it; rt.setKeeperEnabled(it) })
            }
        }
    }
}

/** In-call panel: consent indicator plus captions labelled by side. Renders nothing while the feature is off/idle. */
@Composable
fun SimCaptionPanel(rt: SimCaptionRuntime = EvenStevenApp.instance.simCaptions) {
    val status by rt.status.collectAsState()
    var lines by remember { mutableStateOf(rt.captions.snapshot()) }
    androidx.compose.runtime.DisposableEffect(rt) {
        rt.captions.setListener { lines = it }
        onDispose { rt.captions.setListener { } }
    }
    if (status == CaptionStatus.Off || status == CaptionStatus.Idle) return
    Column(Modifier.fillMaxWidth().padding(8.dp)) {
        Text((if (status.indicatorOn) "\u25CF REC-TEXT  " else "") + status.label(),
            style = MaterialTheme.typography.labelMedium,
            color = if (status is CaptionStatus.Failed || status is CaptionStatus.Silent) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
        lines.takeLast(6).forEach { Text(it.render(), style = MaterialTheme.typography.bodyMedium) }
    }
}

fun CaptionLine.render(): String = when (speaker) { Speaker.FAR -> "Caller: "; Speaker.NEAR -> "You: "; Speaker.BOTH -> "Call: " } + text
