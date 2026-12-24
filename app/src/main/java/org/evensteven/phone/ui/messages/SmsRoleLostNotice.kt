package org.evensteven.phone.ui.messages

import android.annotation.SuppressLint
import android.content.Context
import android.os.Process
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import org.evensteven.phone.R
import org.evensteven.phone.ui.sms.SmsRoleAction

/**
 * #1103 ongoing leg: EvenSteven lost the SMS role while SIM/phone accounts
 * exist, so SIM conversations vanish from Messages without a word. This
 * persistent, dismissible notice names the cause and the fix where the
 * carrier section would be, so the empty list is never silent.
 *
 * Pure decision first ([smsRoleLostNoticeShown]); the composable only renders.
 * Words reuse the #1153 send-time cause phrase ("EvenSteven is not the SMS
 * app") and name the fix ("set EvenSteven as default SMS app").
 */
@Composable
fun SmsRoleLostNotice(
    action: SmsRoleAction,
    accountsExist: Boolean,
    dismissed: Boolean,
    onDismiss: () -> Unit,
    onRequestSmsRole: () -> Unit,
) {
    if (!smsRoleLostNoticeShown(action, accountsExist, dismissed)) return
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp)) {
                Column(Modifier.fillMaxWidth().padding(end = 34.dp)) {
                    Text(
                        text = stringResource(R.string.sms_role_lost_notice_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 2,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.sms_role_lost_notice_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                        maxLines = 3,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = onRequestSmsRole,
                        modifier = Modifier.testTag(TAG_SMS_ROLE_LOST_NOTICE_SET_DEFAULT),
                    ) {
                        Text(stringResource(R.string.set_default))
                    }
                }
            }
            // Close composed LAST (overlay) so TalkBack order stays
            // title -> body -> button -> close in both layouts.
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 6.dp).size(48.dp)
                    .testTag(TAG_SMS_ROLE_LOST_NOTICE_DISMISS),
            ) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.close),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
    Spacer(Modifier.height(8.dp))
}

/** When the lost-SMS-role notice renders: role not held but offerable, accounts exist, not dismissed. */
fun smsRoleLostNoticeShown(
    action: SmsRoleAction,
    accountsExist: Boolean,
    dismissed: Boolean,
): Boolean = !dismissed &&
    action != SmsRoleAction.UNAVAILABLE &&
    action != SmsRoleAction.ALREADY_HELD &&
    accountsExist

/**
 * SIM or phone accounts exist on this device: an active subscription, or a
 * call-capable phone account of another package in the current user (own SIP
 * accounts never count, mirroring SimDiscovery's own-package exclusion).
 * Broader than SimDiscovery eligibility by design: any active subscription
 * (even data-only) or other-package call-capable handle counts, so the
 * notice can appear where no voice-capable SIM exists; it is dismissible.
 */
@SuppressLint("MissingPermission")
fun simOrPhoneAccountsExist(context: Context): Boolean {
    val active = runCatching {
        context.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty()
    }.getOrDefault(emptyList())
    if (active.isNotEmpty()) return true
    val handles = runCatching {
        (context.getSystemService(TelecomManager::class.java))?.callCapablePhoneAccounts.orEmpty()
    }.getOrDefault(emptyList())
    return handles.any {
        it.userHandle == Process.myUserHandle() &&
            it.componentName.packageName != context.packageName
    }
}

private const val TAG_SMS_ROLE_LOST_NOTICE_DISMISS = "sms_role_lost_notice_dismiss"
private const val TAG_SMS_ROLE_LOST_NOTICE_SET_DEFAULT = "sms_role_lost_notice_set_default"
