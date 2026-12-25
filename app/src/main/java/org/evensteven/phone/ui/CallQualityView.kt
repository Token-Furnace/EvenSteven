package org.evensteven.phone.ui

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import java.util.Locale
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.R
import org.evensteven.phone.report.ReportDelivery
import org.evensteven.phone.report.ReportEnvironment
import org.evensteven.phone.report.ReportText
import org.evensteven.phone.sip.CallProblem
import org.evensteven.phone.sip.CallQualitySummary
import org.evensteven.phone.sip.QualityGrade

@StringRes
internal fun CallProblem.textRes(): Int = when (this) {
    CallProblem.NO_SOUND_RECEIVED -> R.string.quality_no_sound
    CallProblem.MICROPHONE_SILENT -> R.string.quality_mic_silent
    CallProblem.NO_PICTURE -> R.string.quality_no_picture
    CallProblem.PICTURE_FROZEN -> R.string.quality_frozen
    CallProblem.PICTURE_BLACK -> R.string.quality_black
    CallProblem.LOSS_RECEIVING -> R.string.quality_loss_in
    CallProblem.LOSS_SENDING -> R.string.quality_loss_out
    CallProblem.DELAY -> R.string.quality_delay
}

@StringRes
internal fun CallProblem.adviceRes(): Int = when (this) {
    CallProblem.NO_SOUND_RECEIVED -> R.string.quality_try_again
    CallProblem.MICROPHONE_SILENT -> R.string.quality_try_mic
    CallProblem.NO_PICTURE, CallProblem.PICTURE_FROZEN -> R.string.quality_try_video
    CallProblem.PICTURE_BLACK -> R.string.quality_try_camera
    CallProblem.LOSS_RECEIVING, CallProblem.LOSS_SENDING, CallProblem.DELAY -> R.string.quality_try_network
}

@StringRes
internal fun QualityGrade.textRes(): Int = when (this) {
    QualityGrade.GOOD -> R.string.quality_good
    QualityGrade.FAIR -> R.string.quality_fair
    QualityGrade.POOR -> R.string.quality_poor
    QualityGrade.UNKNOWN -> R.string.quality_unknown
}

/** One line during the call, only while something is wrong. A tap opens the details. */
@Composable
fun CallProblemLine(problem: CallProblem?, onClick: () -> Unit) {
    if (problem == null) return
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .clickable(onClick = onClick)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag("incall_problem_line"),
    ) {
        Text(
            text = stringResource(problem.textRes()),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

/** The plain-language part: a word per direction, then each problem and one piece of advice. */
@Composable
fun CallQualityVerdict(quality: CallQualitySummary, problems: List<CallProblem>, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().testTag("call_quality"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        QualityRow(stringResource(R.string.quality_you_hear), stringResource(quality.youHear.textRes()))
        QualityRow(stringResource(R.string.quality_your_sound), stringResource(quality.theyHear.textRes()))
        quality.youSee?.let { QualityRow(stringResource(R.string.quality_you_see), stringResource(it.textRes())) }
        quality.theySee?.let { QualityRow(stringResource(R.string.quality_your_picture), stringResource(it.textRes())) }
        if (problems.isEmpty()) {
            Text(stringResource(R.string.quality_no_problems), style = MaterialTheme.typography.bodyMedium)
        } else {
            problems.forEach { problem ->
                Text(
                    stringResource(problem.textRes()),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("call_problem_${problem.name.lowercase()}"),
                )
            }
            val worst = problems.first()
            Text(
                stringResource(worst.adviceRes()),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("call_quality_advice"),
            )
        }
    }
}

/** Estimated sound score (details only). */
@Composable
fun CallQualityScore(quality: CallQualitySummary) {
    val locale = LocalConfiguration.current.locales[0]
    val scoreFormat = remember(locale) {
        NumberFormat.getNumberInstance(locale).apply { minimumFractionDigits = 1; maximumFractionDigits = 1 }
    }
    val scoreText = quality.estimatedScore?.let { stringResource(R.string.quality_score_value, scoreFormat.format(it.toDouble())) }
        ?: stringResource(R.string.quality_unknown)
    Column(Modifier.fillMaxWidth().testTag("call_quality_score")) {
        QualityRow(stringResource(R.string.quality_score), scoreText)
        Text(
            stringResource(R.string.quality_score_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The figures behind the words, for a call that is over. */
@Composable
private fun CallQualityFigures(quality: CallQualitySummary) {
    val locale = LocalConfiguration.current.locales[0]
    val percent = remember(locale) {
        NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 }
    }
    val seconds = remember(locale) {
        NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 }
    }
    @Composable
    fun secondsText(ms: Long) = stringResource(R.string.quality_seconds, seconds.format(ms / 1000.0))
    val unknown = stringResource(R.string.quality_unknown)
    Column(
        Modifier.fillMaxWidth().testTag("call_quality_figures"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        QualityRow(stringResource(R.string.call_stats_audio), quality.audioCodec.ifBlank { unknown })
        if (quality.videoCodec.isNotBlank()) {
            QualityRow(stringResource(R.string.call_stats_video), quality.videoCodec)
        }
        QualityRow(stringResource(R.string.media_encryption_label), quality.encryption.ifBlank { unknown })
        QualityRow(stringResource(R.string.quality_lost_in), percent.format(quality.lossReceivedPercent / 100.0))
        QualityRow(
            stringResource(R.string.quality_lost_out),
            quality.lossSentPercent?.let { percent.format(it / 100.0) } ?: unknown,
        )
        QualityRow(
            stringResource(R.string.quality_round_trip),
            quality.roundTripMs?.let { NumberFormat.getIntegerInstance(locale).format(it) + " ms" } ?: unknown,
        )
        if (quality.silentSeconds > 0) {
            QualityRow(stringResource(R.string.quality_silent_time), secondsText(quality.silentSeconds * 1000L))
        }
        if (quality.youSee != null) {
            QualityRow(stringResource(R.string.quality_frozen_time), secondsText(quality.frozenMs))
            QualityRow(stringResource(R.string.quality_black_time), secondsText(quality.blackSeconds * 1000L))
        }
    }
}

/** Call quality on the card of a finished call: words, figures one tap deeper, and a report to share. */
@Composable
fun CallQualitySection(quality: CallQualitySummary) {
    var details by rememberSaveable { mutableStateOf(false) }
    var sharing by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.quality_title), style = MaterialTheme.typography.titleMedium)
        CallQualityVerdict(quality, quality.problems)
        if (details) {
            CallQualityScore(quality)
            CallQualityFigures(quality)
        }
        Row {
            TextButton(onClick = { details = !details }, modifier = Modifier.testTag("call_quality_details")) {
                Text(stringResource(R.string.quality_details))
            }
            TextButton(onClick = { sharing = true }, modifier = Modifier.testTag("call_quality_share")) {
                Text(stringResource(R.string.quality_share))
            }
        }
    }
    if (sharing) CallQualityReportDialog(quality) { sharing = false }
}

/** Shows the exact text before any other app gets it. */
@Composable
fun CallQualityReportDialog(quality: CallQualitySummary, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val text = remember(quality) { ReportText.callQuality(quality, reportEnvironment()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.report_preview_title)) },
        text = {
            SelectionContainer(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.testTag("call_quality_report_text"),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    ReportDelivery.share(context, text)
                    onDismiss()
                },
                modifier = Modifier.testTag("call_quality_report_share"),
            ) { Text(stringResource(R.string.report_share)) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("call_quality_report_dismiss"),
            ) { Text(stringResource(R.string.close)) }
        },
    )
}

/** The build and phone, for every kind of report. */
internal fun reportEnvironment() = ReportEnvironment(
    build = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
    androidApi = Build.VERSION.SDK_INT,
    phoneModel = "${Build.MANUFACTURER} ${Build.MODEL}".take(60),
)

@Composable
private fun QualityRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f, fill = false).padding(end = 12.dp),
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
    }
}
