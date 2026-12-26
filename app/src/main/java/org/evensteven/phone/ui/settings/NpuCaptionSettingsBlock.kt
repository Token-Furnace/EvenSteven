package org.evensteven.phone.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.R
import org.evensteven.phone.service.npucaption.NpuCaptionInUse
import org.evensteven.phone.service.npucaption.NpuCaptionModel
import org.evensteven.phone.service.npucaption.NpuModelDownloader
import org.evensteven.phone.service.npucaption.NpuModelPack
import org.evensteven.phone.service.npucaption.NpuModelPacks
import org.evensteven.phone.service.npucaption.NpuModelProvisioner

/**
 * Settings > Caption engine block for the NPU caption model (licence-B.md
 * section 5): installed size, the licence accepted on date, the two licence
 * links and remove with confirmation. Removal is refused while a call uses the
 * model ([inUse]): the Remove button in the confirmation stays off and nothing
 * is deleted.
 */
@Composable
internal fun NpuCaptionSettingsBlock(
    pack: NpuModelPack,
    installedMb: Int,
    acceptedLine: String?,
    inUse: Boolean,
    otherEngine: String? = null,
    onWhatYouAgreed: () -> Unit,
    onFullLicence: () -> Unit,
    onRemove: () -> Unit,
) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.padding(vertical = 6.dp)) {
        Text(
            stringResource(R.string.npu_settings_title, pack.displayName),
            modifier = Modifier.testTag("settings_npu_block_title"),
        )
        Text(
            stringResource(R.string.npu_settings_installed, installedMb),
            modifier = Modifier.padding(top = 4.dp).testTag("settings_npu_block_installed"),
        )
        if (acceptedLine != null) {
            Text(
                acceptedLine,
                modifier = Modifier.padding(top = 4.dp).testTag("settings_npu_block_accepted"),
            )
        }
        Row(
            modifier = Modifier.padding(top = 8.dp),
        ) {
            // The summary describes the NVIDIA Open Model License only. A model
            // under another licence must not show terms its user never accepted.
            if (pack.licence.needsAcceptance) {
                TextButton(
                    onClick = onWhatYouAgreed,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 4.dp)
                        .testTag("settings_npu_block_what_you_agreed"),
                ) { Text(stringResource(R.string.npu_settings_what_you_agreed)) }
            }
            TextButton(
                onClick = onFullLicence,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 4.dp)
                    .testTag("settings_npu_block_full_licence"),
            ) {
                Text(
                    stringResource(
                        if (pack.licence.needsAcceptance) R.string.npu_settings_full_licence else R.string.npu_read_full_licence
                    )
                )
            }
            TextButton(
                onClick = { confirm = true },
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 4.dp)
                    .testTag("settings_npu_block_remove"),
            ) { Text(stringResource(R.string.npu_settings_remove, pack.displayName)) }
        }
    }
    if (confirm) {
        NpuRemoveConfirm(
            pack = pack,
            inUse = inUse,
            otherEngine = otherEngine,
            onRemove = {
                confirm = false
                onRemove()
            },
            onKeep = { confirm = false },
        )
    }
}

/**
 * The wired settings block (#834): shown when the selected pack is
 * installed - real size on disk, acceptance line, the two licence
 * links and remove (refused while a call leases the model, both here
 * and atomically in [NpuModelProvisioner.delete]). A leftover
 * unselected pack is offered for removal only. Refreshes when a
 * download lands or fails while settings is open.
 */
@Composable
internal fun NpuCaptionSettingsSection() {
    val context = LocalContext.current
    val pack = NpuModelPacks.selected()
    val unselected = NpuModelPacks.unselected()
    val scope = rememberCoroutineScope()
    val downloadState by NpuModelProvisioner.state.collectAsState()
    val removals by NpuModelProvisioner.removals.collectAsState()

    var staged by remember { mutableStateOf(false) }
    var installedMb by remember { mutableStateOf(0) }
    var acceptedLine by remember { mutableStateOf<String?>(null) }
    var inUse by remember { mutableStateOf(false) }
    var unselectedPresent by remember { mutableStateOf(false) }
    var showSummary by rememberSaveable { mutableStateOf(false) }
    var licenceText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(downloadState, removals) {
        val dir = NpuCaptionModel.modelDir(context, pack)
        staged = withContext(Dispatchers.IO) { NpuModelDownloader.staged(dir, pack) }
        if (staged) {
            installedMb = withContext(Dispatchers.IO) {
                dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } / 1_000_000L
            }.toInt()
            acceptedLine = withContext(Dispatchers.IO) {
                NpuCaptionModel.acceptedLine(context, pack)
            }
            inUse = NpuCaptionInUse.isInUse(pack.id)
        }
        unselectedPresent = withContext(Dispatchers.IO) {
            unselected != null && NpuCaptionModel.modelDir(context, unselected).isDirectory
        }
    }

    if (staged) {
        NpuCaptionSettingsBlock(
            pack = pack,
            installedMb = installedMb,
            acceptedLine = acceptedLine,
            inUse = inUse,
            onWhatYouAgreed = { showSummary = true },
            onFullLicence = {
                scope.launch {
                    licenceText = withContext(Dispatchers.IO) {
                        runCatching { NpuCaptionModel.licenceText(context, pack) }.getOrDefault("")
                    }
                }
            },
            onRemove = {
                scope.launch {
                    // Guarded: a refused delete (a call leases the
                    // model, or a download runs) leaves the block up.
                    val deleted = withContext(Dispatchers.IO) { NpuModelProvisioner.delete(context, pack.id) }
                    if (deleted) staged = false else inUse = NpuCaptionInUse.isInUse(pack.id)
                }
            },
        )
    }
    if (showSummary) {
        NpuSummaryDialog(onDismiss = { showSummary = false })
    }
    licenceText?.let { text ->
        NpuLicenceViewer(name = pack.licence.id, text = text, onDismiss = { licenceText = null })
    }
    if (unselectedPresent) {
        unselected?.let { other ->
            NpuUnselectedPackRemoval(
                pack = other,
                onRemove = {
                    scope.launch {
                        withContext(Dispatchers.IO) { NpuModelProvisioner.delete(context, other.id) }
                        unselectedPresent = false
                    }
                },
            )
        }
    }
}
