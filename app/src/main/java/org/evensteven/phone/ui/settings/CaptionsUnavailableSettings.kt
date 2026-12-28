package org.evensteven.phone.ui.settings

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.R
import org.evensteven.phone.service.LiveCaptionsSupport

/**
 * Settings captions on a phone without a supported NPU (#834): the row answers
 * with the NPU dialog, nothing that could start a speech engine is shown, and
 * the old model stays removable.
 */
@Composable
internal fun CaptionsUnavailableSettings(
    /** The speed test was just not passed: the message opens without a tap (#1543). */
    benchmarkNotPassed: StateFlow<Boolean> = LiveCaptionsSupport.benchmarkNotPassed,
    onBenchmarkNoticeSeen: () -> Unit = LiveCaptionsSupport::benchmarkNoticeSeen,
) {
    var showNpu by rememberSaveable { mutableStateOf(false) }
    val notice by benchmarkNotPassed.collectAsState()

    CaptionsUnavailableRow(
        title = stringResource(R.string.captions_title),
        subtitle = stringResource(R.string.captions_unavailable_subtitle),
        whyLabel = stringResource(R.string.captions_npu_why),
        onClick = { showNpu = true },
    )
    if (showNpu || notice) {
        CaptionsNpuDialog(
            onDismiss = {
                showNpu = false
                onBenchmarkNoticeSeen()
            },
        )
    }
    CaptionsOldMoonshineModelRow()
}

/**
 * The removal row for the old Moonshine model (#834): shown on every
 * phone that still has the folder, supported NPU or not, because the
 * model is unused now and freeing it is always the user's tap.
 */
@Composable
internal fun CaptionsOldMoonshineModelRow() {
    val context = LocalContext.current
    var oldModelMb by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        oldModelMb = withContext(Dispatchers.IO) { oldModelMegabytes(context) }
    }

    oldModelMb?.let { mb ->
        CaptionsOldModelRow(
            sizeMb = mb,
            onDelete = {
                scope.launch {
                    withContext(Dispatchers.IO) { oldMoonshineModelDir(context).deleteRecursively() }
                    oldModelMb = withContext(Dispatchers.IO) { oldModelMegabytes(context) }
                }
            },
        )
    }
}

/** Where versions with the Moonshine engine kept its model (removed in #1299). */
internal fun oldMoonshineModelDir(context: Context): File =
    File(context.filesDir, "models/moonshine/medium-streaming-en")

/** The Moonshine model folder's real size on disk in MB, null when absent. */
private fun oldModelMegabytes(context: Context): Int? {
    val dir = oldMoonshineModelDir(context)
    if (!dir.isDirectory) return null
    val bytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    return (bytes / 1_000_000).toInt().coerceAtLeast(1)
}
