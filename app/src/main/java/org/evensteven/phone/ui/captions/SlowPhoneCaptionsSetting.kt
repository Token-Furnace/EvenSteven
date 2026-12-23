package org.evensteven.phone.ui.captions

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import org.evensteven.phone.R
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.WriteUpWait

/** Pure rules for changing the slow-phone choice (#834). */
internal object SlowPhoneCaptionsRules {
    /** Leaving a choice that saves audio deletes what still waits. */
    fun deletesAudio(from: SlowPhoneCaptions, to: SlowPhoneCaptions): Boolean =
        from.savesAudio && to != from

    fun needsConfirmation(from: SlowPhoneCaptions, to: SlowPhoneCaptions, pending: Int): Boolean =
        deletesAudio(from, to) && pending > 0

    /** Turning captions on, or learning that the phone is slow, with no answer yet. */
    fun asksNow(captionsEnabled: Boolean, speed: CaptionSpeed): Boolean =
        captionsEnabled && speed == CaptionSpeed.SLOW
}

/**
 * The slow-phone part of the captions settings (#834): the speed, the current
 * choice in words, which opens the walkthrough, and the audio still waiting.
 *
 * Composed even while captions are off, so that it sees them being turned on:
 * on a phone known to be slow with no answer yet, the walkthrough opens then,
 * before any call. [pending] holds the recorded side of each waiting call.
 *
 * [onChoose] gets the choice first; [onDeleteSavedAudio] follows when the user
 * leaves a choice that saves audio, also with nothing [pending] because the list
 * can be stale. [onCheckAgain] null hides the button.
 */
@Composable
internal fun SlowPhoneCaptionsSettings(
    captionsEnabled: Boolean,
    speed: CaptionSpeed,
    choice: SlowPhoneCaptions,
    pending: List<CaptionDirection>,
    onChoose: (SlowPhoneCaptions) -> Unit,
    onDeleteSavedAudio: () -> Unit,
    onCheckAgain: (() -> Unit)?,
    waitReason: () -> WriteUpWait = { WriteUpWait.NONE },
) {
    var walkOpen by rememberSaveable { mutableStateOf(false) }
    var confirmOpen by rememberSaveable { mutableStateOf(false) }
    // What the open confirmation will switch to; null = only delete.
    var confirmChoice by rememberSaveable { mutableStateOf<SlowPhoneCaptions?>(null) }

    val asksNow = SlowPhoneCaptionsRules.asksNow(captionsEnabled, speed)
    var askedNow by rememberSaveable { mutableStateOf(asksNow) }
    LaunchedEffect(asksNow) {
        if (asksNow && !askedNow && choice == SlowPhoneCaptions.ASK) walkOpen = true
        askedNow = asksNow
    }

    // Waiting audio stays visible and deletable after captions are switched off.
    if (!captionsEnabled && pending.isEmpty()) return

    fun apply(to: SlowPhoneCaptions) {
        onChoose(to)
        if (SlowPhoneCaptionsRules.deletesAudio(choice, to)) onDeleteSavedAudio()
    }

    fun change(to: SlowPhoneCaptions) {
        walkOpen = false
        when {
            to == choice -> Unit
            SlowPhoneCaptionsRules.needsConfirmation(choice, to, pending.size) -> {
                confirmChoice = to
                confirmOpen = true
            }
            else -> apply(to)
        }
    }

    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(
            stringResource(
                when (speed) {
                    CaptionSpeed.FAST -> R.string.caption_speed_fast
                    CaptionSpeed.SLOW -> R.string.caption_speed_slow
                    CaptionSpeed.UNKNOWN -> R.string.caption_speed_unknown
                }
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("settings_caption_speed"),
        )
        if (onCheckAgain != null) {
            TextButton(
                onClick = onCheckAgain,
                modifier = Modifier.testTag("settings_caption_speed_check"),
            ) { Text(stringResource(R.string.caption_speed_check_again)) }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { walkOpen = true }
                .testTag("settings_slow_captions_row")
                .padding(vertical = 6.dp),
        ) {
            Text(
                stringResource(R.string.slow_captions_setting_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
            )
            Text(
                stringResource(
                    when (choice) {
                        SlowPhoneCaptions.ASK -> R.string.slow_captions_ask
                        SlowPhoneCaptions.MY_SIDE_LATER -> R.string.slow_captions_now_my_later
                        SlowPhoneCaptions.THEIR_SIDE_LATER -> R.string.slow_captions_now_their_later
                        SlowPhoneCaptions.OTHER_PERSON_ONLY -> R.string.slow_captions_now_other_only
                        SlowPhoneCaptions.MY_SIDE_ONLY -> R.string.slow_captions_now_my_only
                        SlowPhoneCaptions.OFF -> R.string.slow_captions_off
                    }
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("settings_slow_captions_choice"),
            )
        }
        if (pending.isNotEmpty()) {
            Column(Modifier.testTag("settings_slow_captions_pending")) {
                CaptionDirection.entries.forEach { side ->
                    val count = pending.count { it == side }
                    if (count > 0) {
                        Text(
                            stringResource(
                                if (side == CaptionDirection.NEAR) R.string.slow_captions_pending_mine
                                else R.string.slow_captions_pending_theirs,
                                count,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                WriteUpWaitLine(waitReason)
            }
            TextButton(
                onClick = {
                    confirmChoice = null
                    confirmOpen = true
                },
                modifier = Modifier.testTag("settings_slow_captions_delete"),
            ) { Text(stringResource(R.string.slow_captions_delete)) }
        }
    }
    if (walkOpen) {
        Dialog(onDismissRequest = { walkOpen = false }) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.testTag("settings_slow_walk"),
            ) {
                SlowPhoneWalkthrough(
                    onChoose = ::change,
                    onDismiss = { walkOpen = false },
                    dismissLabel = stringResource(R.string.cancel),
                    modifier = Modifier.padding(8.dp),
                    onAsk = if (choice == SlowPhoneCaptions.ASK) null
                    else ({ change(SlowPhoneCaptions.ASK) }),
                )
            }
        }
    }
    if (confirmOpen) {
        AlertDialog(
            onDismissRequest = { confirmOpen = false },
            modifier = Modifier.testTag("settings_slow_captions_confirm"),
            title = { Text(stringResource(R.string.slow_captions_delete_title)) },
            text = { Text(stringResource(R.string.slow_captions_delete_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmOpen = false
                        confirmChoice?.let(::apply) ?: onDeleteSavedAudio()
                    },
                    modifier = Modifier.testTag("settings_slow_captions_confirm_delete"),
                ) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmOpen = false },
                    modifier = Modifier.testTag("settings_slow_captions_confirm_cancel"),
                ) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
