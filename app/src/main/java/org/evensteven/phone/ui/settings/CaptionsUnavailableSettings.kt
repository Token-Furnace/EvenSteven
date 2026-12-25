package org.evensteven.phone.ui.settings

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.R
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.service.moonshine.MoonshineModelProvisioner

/**
 * Settings captions on a phone without a supported NPU (#834): the row answers
 * with the NPU dialog, nothing that could start a speech engine is shown, and
 * the old model and waiting audio stay removable.
 */
@Composable
internal fun CaptionsUnavailableSettings(
    pendingNearAudio: Int,
    onDeleteSavedNearAudio: () -> Unit,
) {
    val context = LocalContext.current
    var showNpu by rememberSaveable { mutableStateOf(false) }
    var oldModelMb by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        oldModelMb = withContext(Dispatchers.IO) { oldModelMegabytes(context) }
    }

    CaptionsUnavailableRow(
        title = stringResource(R.string.captions_title),
        subtitle = stringResource(R.string.captions_unavailable_subtitle),
        whyLabel = stringResource(R.string.captions_npu_why),
        onClick = { showNpu = true },
    )
    if (showNpu) {
        CaptionsNpuDialog(onDismiss = { showNpu = false })
    }
    oldModelMb?.let { mb ->
        CaptionsOldModelRow(
            sizeMb = mb,
            onDelete = {
                scope.launch {
                    withContext(Dispatchers.IO) { MoonshineModelProvisioner.delete(context) }
                    oldModelMb = withContext(Dispatchers.IO) { oldModelMegabytes(context) }
                }
            },
        )
    }
    if (pendingNearAudio > 0) {
        SlowPhoneCaptionsSettings(
            speed = CaptionSpeed.UNKNOWN,
            choice = SlowPhoneCaptions.ASK,
            pendingAudio = pendingNearAudio,
            onChoose = {},
            onDeleteSavedAudio = onDeleteSavedNearAudio,
            onCheckAgain = null,
            showChoices = false,
        )
    }
}

/** The Moonshine model folder's real size on disk in MB, null when absent. */
private fun oldModelMegabytes(context: Context): Int? {
    val dir = MoonshineModelProvisioner.modelDir(context)
    if (!dir.isDirectory) return null
    val bytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    return (bytes / 1_000_000).toInt().coerceAtLeast(1)
}
