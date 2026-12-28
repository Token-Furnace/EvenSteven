package org.evensteven.phone.ui.incall

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam

/**
 * #1477: the late/lost headset notice banner, shared by the call screen and the
 * video overlay. Silent surface; the one-shot alert lives in the coordinator.
 * ffbb5dba: both failed and lost carry "Try headset"; connecting does not.
 */
@Composable
internal fun BTHeadsetNoticeBanner(
    textResId: Int,
    showTryHeadset: Boolean,
    onTryHeadset: () -> Unit,
    eventsSink: EvenStevenEventSinkSeam,
    statusLine: String? = null
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier
            .testTag("in_call_bt_headset_notice")
            .semantics { liveRegion = LiveRegionMode.Polite }
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = stringResource(textResId),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onErrorContainer,
                textAlign = TextAlign.Center
            )
            statusLine?.let { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f),
                    textAlign = TextAlign.Center
                )
            }
            if (showTryHeadset) TextButton(
                onClick = {
                    onTryHeadset()
                    eventsSink.press(InCallTags.BT_HEADSET_TRY)
                },
                modifier = Modifier.testTag("in_call_bt_headset_try")
            ) {
                Text(stringResource(R.string.bt_headset_try_headset))
            }
        }
    }
}
