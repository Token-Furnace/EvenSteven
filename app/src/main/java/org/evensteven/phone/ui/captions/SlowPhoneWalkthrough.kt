package org.evensteven.phone.ui.captions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.SlowPhoneCaptions

/**
 * Walks the user through what to do when this phone cannot caption both sides
 * live (#834). The same steps are used in the call and in Settings. Nothing is
 * preselected, and [onChoose] is called only by the last tap.
 *
 * [onAsk] non-null adds "Ask me during a call" to the first screen.
 */
@Composable
internal fun SlowPhoneWalkthrough(
    onChoose: (SlowPhoneCaptions) -> Unit,
    onDismiss: () -> Unit,
    dismissLabel: String,
    modifier: Modifier = Modifier,
    onAsk: (() -> Unit)? = null,
) {
    var step by rememberSaveable { mutableStateOf(SlowPhoneStep.SIDES) }
    var both by rememberSaveable { mutableStateOf(false) }
    val walk = SlowPhoneWalk(step, both)

    fun show(next: SlowPhoneWalk) {
        step = next.step
        both = next.both
    }

    fun pick(pick: SlowPhonePick) {
        val next = walk.pick(pick)
        show(next.walk)
        next.choice?.let(onChoose)
    }

    BackHandler(enabled = walk.back() != null) { walk.back()?.let(::show) }

    // Each step starts at its top.
    val scroll = remember(step) { ScrollState(0) }
    Column(
        modifier
            .verticalScroll(scroll)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(
            stringResource(
                when (step) {
                    SlowPhoneStep.SIDES -> R.string.slow_captions_title
                    SlowPhoneStep.WHICH_LIVE -> R.string.slow_captions_which_title
                    SlowPhoneStep.CONFIRM_RECORD_OTHER -> R.string.slow_captions_record_title
                }
            ),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { heading() }.testTag("slow_walk_title"),
        )
        when (step) {
            SlowPhoneStep.SIDES -> {
                Note(stringResource(R.string.slow_captions_intro))
                Choice(
                    title = stringResource(R.string.slow_captions_both),
                    body = stringResource(R.string.slow_captions_both_body),
                    tag = "slow_walk_both",
                    onClick = { pick(SlowPhonePick.BOTH) },
                )
                Choice(
                    title = stringResource(R.string.slow_captions_one),
                    body = stringResource(R.string.slow_captions_one_body),
                    tag = "slow_walk_one",
                    onClick = { pick(SlowPhonePick.ONE_SIDE) },
                )
                Choice(
                    title = stringResource(R.string.slow_captions_off),
                    body = null,
                    tag = "slow_walk_off",
                    onClick = { pick(SlowPhonePick.OFF) },
                )
                if (onAsk != null) {
                    Choice(
                        title = stringResource(R.string.slow_captions_ask),
                        body = null,
                        tag = "slow_walk_ask",
                        onClick = onAsk,
                    )
                }
                Note(stringResource(R.string.slow_captions_change))
            }
            SlowPhoneStep.WHICH_LIVE -> {
                val suggested = stringResource(R.string.slow_captions_suggested)
                val other = stringResource(R.string.slow_captions_them)
                Choice(
                    title = stringResource(R.string.slow_captions_suggested_format, other, suggested),
                    body = stringResource(
                        if (both) R.string.slow_captions_them_records else R.string.slow_captions_them_only
                    ),
                    tag = "slow_walk_other_live",
                    onClick = { pick(SlowPhonePick.OTHER_PERSON_LIVE) },
                )
                Choice(
                    title = stringResource(R.string.slow_captions_me),
                    body = stringResource(
                        if (both) R.string.slow_captions_me_records else R.string.slow_captions_me_only
                    ),
                    tag = "slow_walk_me_live",
                    onClick = { pick(SlowPhonePick.ME_LIVE) },
                )
                // On screen before the tap that agrees to a recording.
                if (both) Note(stringResource(R.string.slow_captions_storage))
            }
            SlowPhoneStep.CONFIRM_RECORD_OTHER -> {
                Note(stringResource(R.string.slow_captions_record_law))
                Note(stringResource(R.string.slow_captions_storage))
                Choice(
                    title = stringResource(R.string.slow_captions_record),
                    body = null,
                    tag = "slow_walk_record_other",
                    onClick = { pick(SlowPhonePick.RECORD_OTHER_PERSON) },
                )
            }
        }
        if (step != SlowPhoneStep.SIDES) {
            TextButton(
                onClick = { walk.back()?.let(::show) },
                modifier = Modifier.testTag("slow_walk_back"),
            ) { Text(stringResource(R.string.slow_captions_back)) }
        }
        TextButton(
            onClick = onDismiss,
            modifier = Modifier.testTag("slow_walk_dismiss"),
        ) { Text(dismissLabel) }
    }
}

@Composable
private fun Note(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 6.dp),
    )
}

@Composable
private fun Choice(title: String, body: String?, tag: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp)
            .testTag(tag),
    ) {
        // Inside the button, so TalkBack reads what is stored before the tap.
        Column(Modifier.fillMaxWidth()) {
            Text(title, style = MaterialTheme.typography.labelLarge)
            if (body != null) Text(body, style = MaterialTheme.typography.bodySmall)
        }
    }
}
