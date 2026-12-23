package org.evensteven.phone.ui.incall

import android.app.KeyguardManager
import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CaptionPlan
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.ui.captions.SlowPhoneWalkthrough

/** When the slow-phone question may be on the in-call screen (#834). */
object SlowPhonePrompt {
    /**
     * Call the user closed the question in. Process-wide on purpose: leaving and
     * reopening the call screen must not ask twice in one call. Never persisted,
     * so the next call asks again.
     */
    var dismissedCallId by mutableStateOf<String?>(null)
        private set

    fun dismiss(callId: String) {
        dismissedCallId = callId
    }

    /**
     * Only in a running call, never over a second call or the keypad, and never
     * on the lock screen: whoever holds a locked phone must not be able to agree
     * to a recording for its owner.
     */
    fun visible(
        plan: CaptionPlan?,
        callId: String,
        phase: CallPhase,
        hasOtherCall: Boolean,
        keypadVisible: Boolean,
        locked: Boolean,
        dismissedCallId: String?,
    ): Boolean = plan?.ask == true && phase == CallPhase.ACTIVE && !hasOtherCall &&
        !keypadVisible && !locked && dismissedCallId != callId
}

/**
 * The slow-phone question as a card in the call screen's own flow, not a dialog:
 * hang-up, mute and an incoming call stay visible and usable. The caller limits
 * the height; the steps of [SlowPhoneWalkthrough] scroll.
 */
@Composable
internal fun SlowPhoneCaptionsCard(
    onChoose: (SlowPhoneCaptions) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    // The keyguard can come up between drawing and tapping; ask it again.
    val choose = { choice: SlowPhoneCaptions ->
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isKeyguardLocked != true) onChoose(choice)
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .testTag("incall_slow_captions"),
    ) {
        SlowPhoneWalkthrough(
            onChoose = choose,
            onDismiss = onDismiss,
            dismissLabel = stringResource(R.string.recording_consent_cancel),
        )
    }
}
