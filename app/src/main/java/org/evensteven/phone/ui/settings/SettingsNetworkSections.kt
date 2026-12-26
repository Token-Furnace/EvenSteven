package org.evensteven.phone.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.network.EmbeddedTailscaleManager
import org.evensteven.phone.network.EmbeddedTailscaleState
import org.evensteven.phone.ui.sms.SmsRoleAction
import org.evensteven.phone.telecom.ScreeningRoleAction
import org.evensteven.phone.push.PushMode

// ---------- Default dialer / battery banners ----------

@Composable
internal fun DefaultDialerBanner(isDefaultDialer: Boolean, onRequestDefaultDialer: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (isDefaultDialer) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.primaryContainer
        },
        modifier = Modifier.fillMaxWidth()
    ) {
        // Compact/font-large (#8 slice 9): button drops below the text so the
        // weighted column keeps full width (at 360dp/1.3 the Button's intrinsic
        // width squeezed it to ~55dp and words broke mid-word). Normal layout
        // below is the original Row, unchanged.
        BoxWithConstraints {
            // Threshold is banner-internal width: the sheet pads 20dp/side, so
            // 300dp here ≡ 340dp screen (checker-verified from ui-Lines dump:
            // banner measures 320dp at a 360dp screen — a 340dp internal
            // threshold would compact ordinary phones at font 1.0).
            val compactBanner = maxWidth < 300.dp || LocalDensity.current.fontScale >= 1.2f
            if (compactBanner) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (isDefaultDialer) Icons.Rounded.CheckCircle else Icons.Rounded.PhoneAndroid,
                            contentDescription = null,
                            tint = if (isDefaultDialer) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            }
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = if (isDefaultDialer) {
                                    stringResource(R.string.default_dialer_active)
                                } else {
                                    stringResource(R.string.default_dialer_title)
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium
                            )
                            if (!isDefaultDialer) {
                                Text(
                                    text = stringResource(R.string.default_dialer_subtitle),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                    if (!isDefaultDialer) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            Button(onClick = onRequestDefaultDialer) {
                                Text(stringResource(R.string.set_default))
                            }
                        }
                    }
                }
            } else {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = if (isDefaultDialer) Icons.Rounded.CheckCircle else Icons.Rounded.PhoneAndroid,
                    contentDescription = null,
                    tint = if (isDefaultDialer) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    }
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = if (isDefaultDialer) {
                            stringResource(R.string.default_dialer_active)
                        } else {
                            stringResource(R.string.default_dialer_title)
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium
                    )
                    if (!isDefaultDialer) {
                        Text(
                            text = stringResource(R.string.default_dialer_subtitle),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                if (!isDefaultDialer) {
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = onRequestDefaultDialer) {
                        Text(stringResource(R.string.set_default))
                    }
                }
            }
            }
        }
    }
    Spacer(Modifier.height(14.dp))
}

/**
 * Independent CALL_SCREENING role banner (#35). The button shows for
 * REQUEST_SCREENING (in-app role request) and for OPEN_DEFAULT_APPS_SETTINGS
 * (devices whose RoleManager reports the role unavailable, e.g. Samsung:
 * grant from system Default-apps settings instead). Separate from the
 * default-dialer banner: granting screening never changes Phone, SMS or
 * dialer defaults.
 */
@Composable
internal fun CallScreeningBanner(
    action: ScreeningRoleAction,
    onRequestScreeningRole: () -> Unit
) {
    val held = action == ScreeningRoleAction.ALREADY_HELD
    val showRequest = action == ScreeningRoleAction.REQUEST_SCREENING ||
        action == ScreeningRoleAction.OPEN_DEFAULT_APPS_SETTINGS
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (held) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.primaryContainer
        },
        modifier = Modifier.fillMaxWidth()
    ) {
        // Compact/font-large (#8 slice 9): same button-below-text restructure
        // as DefaultDialerBanner; normal layout below is the original Row.
        BoxWithConstraints {
            // Threshold is banner-internal width: the sheet pads 20dp/side, so
            // 300dp here ≡ 340dp screen (checker-verified from ui-Lines dump:
            // banner measures 320dp at a 360dp screen — a 340dp internal
            // threshold would compact ordinary phones at font 1.0).
            val compactBanner = maxWidth < 300.dp || LocalDensity.current.fontScale >= 1.2f
            if (compactBanner) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (held) Icons.Rounded.CheckCircle else Icons.Rounded.Security,
                            contentDescription = null,
                            tint = if (held) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            }
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = stringResource(
                                    if (held) R.string.screening_role_active else R.string.screening_role_title
                                ),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium
                            )
                            if (showRequest) {
                                Text(
                                    text = stringResource(R.string.screening_role_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                )
                            }
                        }
                    }
                    if (showRequest) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            Button(onClick = onRequestScreeningRole) {
                                Text(stringResource(R.string.screening_role_action))
                            }
                        }
                    }
                }
            } else {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = if (held) Icons.Rounded.CheckCircle else Icons.Rounded.Security,
                    contentDescription = null,
                    tint = if (held) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    }
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(
                            if (held) R.string.screening_role_active else R.string.screening_role_title
                        ),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium
                    )
                    if (showRequest) {
                        Text(
                            text = stringResource(R.string.screening_role_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                        )
                    }
                }
                if (showRequest) {
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = onRequestScreeningRole) {
                        Text(stringResource(R.string.screening_role_action))
                    }
                }
            }
            }
        }
    }
    Spacer(Modifier.height(14.dp))
}

/**
 * SMS-role offer (#38/#39 activation slice). Proof flavor only in effect:
 * the action is UNAVAILABLE in release builds (producer gate), so this
 * banner never renders there. Mirrors [CallScreeningBanner] simplified.
 */
@Composable
internal fun SmsRoleBanner(
    action: SmsRoleAction,
    onRequestSmsRole: () -> Unit
) {
    if (action == SmsRoleAction.UNAVAILABLE) return
    val held = action == SmsRoleAction.ALREADY_HELD
    val showRequest = action == SmsRoleAction.REQUEST_SMS ||
        action == SmsRoleAction.OPEN_DEFAULT_APPS_SETTINGS
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (held) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.primaryContainer
        },
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (held) Icons.Rounded.CheckCircle else Icons.Rounded.Security,
                contentDescription = null,
                tint = if (held) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.onPrimaryContainer
                }
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(
                        if (held) R.string.sms_role_active else R.string.sms_role_title
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium
                )
                if (showRequest) {
                    Text(
                        text = stringResource(R.string.sms_role_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                    )
                }
            }
            if (showRequest) {
                Spacer(Modifier.width(8.dp))
                Button(onClick = onRequestSmsRole) {
                    Text(stringResource(R.string.sms_role_action))
                }
            }
        }
    }
    Spacer(Modifier.height(14.dp))
}

@Composable
internal fun BatteryOptimizationBanner(onOpenBatterySettings: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Rounded.BatteryAlert,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onTertiaryContainer
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.battery_opt_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
                Text(
                    text = stringResource(R.string.battery_opt_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f)
                )
                if (BatteryExemption.isSamsung()) {
                    Text(
                        text = stringResource(R.string.battery_opt_samsung_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f)
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(
                onClick = onOpenBatterySettings,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(stringResource(R.string.allow))
            }
        }
    }
    Spacer(Modifier.height(14.dp))
}

/** #1402: notifications denied means an incoming SIP call may show nowhere; one tap to fix. */
@Composable
internal fun NotificationsDeniedBanner(onOpenNotificationSettings: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Rounded.NotificationsActive,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onTertiaryContainer
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.notifications_denied_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
                Text(
                    text = stringResource(R.string.notifications_denied_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f)
                )
            }
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(
                onClick = onOpenNotificationSettings,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(stringResource(R.string.allow))
            }
        }
    }
    Spacer(Modifier.height(14.dp))
}

@Composable
internal fun FullScreenIntentExplainerBanner(onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Rounded.PhoneAndroid,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onTertiaryContainer
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.fsi_explainer_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
                Text(
                    text = stringResource(R.string.fsi_explainer_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f)
                )
            }
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(
                onClick = onOpenSettings,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                // Reuses the battery banner's existing "Settings" string.
                Text(stringResource(R.string.battery_opt_action))
            }
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.close),
                    tint = MaterialTheme.colorScheme.onTertiaryContainer
                )
            }
        }
    }
    Spacer(Modifier.height(14.dp))
}

// ---------- Tailscale (embedded + system) card ----------

/** Immutable snapshot of everything the Tailscale card renders; no settings/repository types. */
internal data class TailscaleCardState(
    // Issue #23: false in AAR-less builds (no gomobile bridge compiled in);
    // the embedded half then renders disabled/unavailable while the
    // system-Tailscale half stays fully usable.
    val embeddedAvailable: Boolean = true,
    val embeddedEnabled: Boolean,
    val embeddedState: EmbeddedTailscaleState,
    val embeddedTailscaleIp: String,
    val embeddedDetail: String,
    val embeddedLoginUrl: String,
    val systemInstalled: Boolean,
    val systemConnected: Boolean,
    val systemTailscaleIp: String?,
    /** A restored node sign-in is pending and NEEDS_LOGIN means it stopped being valid (#783). */
    val restoredSignInInvalid: Boolean = false
)

@Composable
internal fun TailscaleSettingsCard(
    state: TailscaleCardState,
    onToggleEmbedded: (Boolean) -> Unit,
    onOpenEmbeddedLogin: () -> Unit,
    onAskNewSignInAddress: () -> Unit,
    onConfigureClick: () -> Unit,
    onRefreshSystem: () -> Unit,
    onOpenSystem: () -> Unit
) {
    val embState = state.embeddedState
    val derived = embeddedTailscaleStatusText(
        embeddedEnabled = state.embeddedEnabled,
        state = embState,
        embeddedTailscaleIp = state.embeddedTailscaleIp,
        embeddedDetail = state.embeddedDetail,
        systemVpnPresent = state.systemConnected,
        systemVpnAddress = state.systemTailscaleIp,
        restoredSignInInvalid = state.restoredSignInInvalid
    )
    val tsDotColor = when (derived.kind) {
        EmbeddedTailscaleStatusTextKind.CONNECTED -> Color(0xFF34A853)
        EmbeddedTailscaleStatusTextKind.STARTING -> Color(0xFFFBBC04)
        EmbeddedTailscaleStatusTextKind.NEEDS_LOGIN,
        EmbeddedTailscaleStatusTextKind.NEEDS_LOGIN_RESTORED -> Color(0xFFFF9800)
        EmbeddedTailscaleStatusTextKind.ERROR -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.outline
    }
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    // #1192: one toggleable stop per switch row; the label texts merge
                    // into the row stop, so the Switch below is visual only.
                    .toggleable(
                        value = state.embeddedEnabled,
                        enabled = state.embeddedAvailable,
                        role = Role.Switch,
                        onValueChange = onToggleEmbedded
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Rounded.VpnLock,
                    contentDescription = null,
                    tint = if (derived.kind == EmbeddedTailscaleStatusTextKind.CONNECTED) {
                        Color(0xFF34A853)
                    } else {
                        MaterialTheme.colorScheme.primary
                    }
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = stringResource(R.string.ts_embedded_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(Modifier.width(6.dp))
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(tsDotColor)
                        )
                    }
                    // Issue #23: in AAR-less builds the bridge can never start;
                    // show the existing unavailable detail instead of STOPPED.
                    val statusText = if (!state.embeddedAvailable) {
                        stringResource(
                            R.string.ts_embedded_error,
                            EmbeddedTailscaleManager.UNAVAILABLE_DETAIL
                        )
                    } else when (derived.kind) {
                        EmbeddedTailscaleStatusTextKind.CONNECTED ->
                            stringResource(R.string.ts_embedded_connected, derived.argument.orEmpty())
                        EmbeddedTailscaleStatusTextKind.STARTING ->
                            stringResource(R.string.ts_embedded_starting)
                        EmbeddedTailscaleStatusTextKind.NEEDS_LOGIN ->
                            stringResource(R.string.ts_embedded_needs_login)
                        EmbeddedTailscaleStatusTextKind.NEEDS_LOGIN_RESTORED ->
                            stringResource(R.string.ts_restored_signin_invalid)
                        EmbeddedTailscaleStatusTextKind.ERROR ->
                            stringResource(R.string.ts_embedded_error, derived.argument.orEmpty())
                        EmbeddedTailscaleStatusTextKind.OFF_SYSTEM_VPN ->
                            stringResource(R.string.ts_embedded_off_system_vpn)
                        EmbeddedTailscaleStatusTextKind.OFF ->
                            stringResource(R.string.access_state_off)
                        EmbeddedTailscaleStatusTextKind.STOPPED_SUBTITLE ->
                            stringResource(R.string.ts_embedded_subtitle)
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (!state.embeddedAvailable || derived.kind == EmbeddedTailscaleStatusTextKind.ERROR) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = state.embeddedEnabled,
                    onCheckedChange = null,
                    enabled = state.embeddedAvailable
                )
            }

            // Issue #366: guided sign-in. When the node needs login, explain the
            // browser handoff and show the login URL in-app (selectable, with a
            // copy button) instead of hiding it behind the small Sign in button.
            if (state.embeddedAvailable && embState == EmbeddedTailscaleState.NEEDS_LOGIN && state.embeddedLoginUrl.isNotBlank()) {
                val loginUrl = state.embeddedLoginUrl
                val context = LocalContext.current
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.ts_embedded_login_explainer),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SelectionContainer(modifier = Modifier.weight(1f)) {
                            Text(
                                text = loginUrl,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        val copyLabel = stringResource(R.string.ts_embedded_copy)
                        IconButton(
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                clipboard?.setPrimaryClip(ClipData.newPlainText(copyLabel, loginUrl))
                            }
                        ) {
                            Icon(
                                Icons.Rounded.ContentCopy,
                                contentDescription = copyLabel,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (state.embeddedAvailable && embState == EmbeddedTailscaleState.NEEDS_LOGIN && state.embeddedLoginUrl.isNotBlank()) {
                    Button(
                        onClick = onOpenEmbeddedLogin,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(stringResource(R.string.ts_embedded_sign_in))
                    }
                }
                // Issue #366 blank loginUrl: the guided card shows neither the
                // address nor the Sign in button, and nothing re-asks for a new
                // address by itself (auto-reconnect skips NEEDS_LOGIN), so offer
                // the re-request here instead of leaving a dead card: restart the
                // node so control issues a fresh sign-in address.
                if (state.embeddedAvailable && embState == EmbeddedTailscaleState.NEEDS_LOGIN && state.embeddedLoginUrl.isBlank()) {
                    Button(
                        onClick = onAskNewSignInAddress,
                        modifier = Modifier.testTag("tailscale_ask_signin_button"),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(stringResource(R.string.ts_embedded_ask_new_signin))
                    }
                }
                if (state.embeddedAvailable) {
                    OutlinedButton(
                        onClick = onConfigureClick,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(stringResource(R.string.ts_embedded_configure))
                    }
                }
                Spacer(Modifier.weight(1f))
                if (state.systemInstalled && (!state.embeddedEnabled || !state.embeddedAvailable)) {
                    IconButton(onClick = onRefreshSystem, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.refresh_button), modifier = Modifier.size(18.dp))
                    }
                    TextButton(onClick = onOpenSystem) {
                        Text(stringResource(R.string.tailscale_open))
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(16.dp))
}

// ---------- Push notifications card ----------

/** Immutable snapshot of everything the Push card renders; runtime/repository types stay in the sheet. */
internal data class PushCardState(
    val pushEnabled: Boolean,
    val pushConnected: Boolean,
    val pushStatusDetail: String,
    val pushMode: PushMode,
    val displayEndpoint: String
)

@Composable
internal fun PushSettingsCard(
    state: PushCardState,
    onTogglePush: (Boolean) -> Unit,
    onConfigureClick: () -> Unit,
    onCopyEndpointClick: () -> Unit,
    onTestWakeClick: () -> Unit
) {
    val pushActive = state.pushEnabled
    val pushColor = when {
        pushActive && state.pushConnected -> Color(0xFF34A853)
        pushActive -> Color(0xFFFBBC04)
        else -> MaterialTheme.colorScheme.outline
    }
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    // #1192: one toggleable stop per switch row; the label texts merge
                    // into the row stop, so the Switch below is visual only.
                    .toggleable(
                        value = state.pushEnabled,
                        role = Role.Switch,
                        onValueChange = onTogglePush
                    )
            ) {
                Icon(
                    imageVector = Icons.Rounded.NotificationsActive,
                    contentDescription = null,
                    tint = if (pushActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(pushColor)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.push_card_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    val derived = pushSubtitleText(state.pushEnabled, state.pushMode, state.pushStatusDetail)
                    val subtitleText = when (derived.kind) {
                        PushSubtitleKind.DISABLED -> stringResource(R.string.push_status_disabled)
                        PushSubtitleKind.DETAIL -> derived.detailText.orEmpty()
                        PushSubtitleKind.ACTIVE -> stringResource(R.string.push_status_active)
                    }
                    Text(
                        text = subtitleText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = state.pushEnabled,
                    onCheckedChange = null
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onConfigureClick,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(stringResource(R.string.ts_embedded_configure))
                }
                if (state.displayEndpoint.isNotBlank()) {
                    OutlinedButton(
                        onClick = onCopyEndpointClick,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.push_copy_endpoint))
                    }
                }
                Spacer(Modifier.weight(1f))
                if (pushActive) {
                    TextButton(onClick = onTestWakeClick) {
                        Text(stringResource(R.string.push_test_wake))
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(16.dp))
}
