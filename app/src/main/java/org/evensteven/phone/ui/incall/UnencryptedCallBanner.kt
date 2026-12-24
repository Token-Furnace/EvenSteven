package org.evensteven.phone.ui.incall

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.evensteven.phone.R
import org.evensteven.phone.model.CallProtection

/**
 * Issue #50, owner: "there should always be a banner that is unmistackable that
 * says UNENCRYPTED CALL". It has no close button on purpose; it goes away only
 * when the call itself is protected. Fixed white on red, so no theme or
 * wallpaper colour can soften it.
 */
@Composable
internal fun UnencryptedCallBanner(protection: CallProtection?) {
    val detail = when (protection) {
        null, CallProtection.PROTECTED -> return
        CallProtection.CHECKING -> {
            CheckingSecurityLine()
            return
        }
        CallProtection.CALL_UNENCRYPTED -> R.string.unencrypted_call_audio
        CallProtection.SIP_AND_CALL_UNENCRYPTED -> R.string.unencrypted_call_sip_and_audio
    }
    Surface(
        color = Color(0xFFB3001B),
        contentColor = Color.White,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .testTag("unencrypted_call_banner"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.unencrypted_call_title),
                fontSize = 17.sp,
                lineHeight = 20.sp,
                fontWeight = FontWeight.Black,
                textAlign = TextAlign.Center,
            )
            Text(
                text = stringResource(detail),
                fontSize = 12.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Before the answer nobody knows yet whether the audio will be encrypted. */
@Composable
private fun CheckingSecurityLine() {
    Text(
        text = stringResource(R.string.call_checking_security),
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .testTag("checking_security"),
    )
}
