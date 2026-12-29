package org.evensteven.phone.ui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import org.evensteven.phone.R
import org.evensteven.phone.data.RoleConsent

/**
 * Google Play prominent disclosure: a role request is launched only by
 * [agree]. [notNow] requests nothing, and the next tap explains again. The
 * answer is saved, because the data is used only while it is "agreed".
 */
class RoleConsentGate(
    private val shown: MutableState<RoleConsent?>,
    private val save: (RoleConsent, Boolean) -> Unit,
    private val launch: (RoleConsent) -> Unit,
) {
    fun request(consent: RoleConsent) {
        shown.value = consent
    }

    /** First-run setup displays the full calls disclosure inline. */
    fun answerSetupCalls(agreed: Boolean) {
        if (shown.value != null) return
        request(RoleConsent.CALLS)
        if (agreed) agree() else notNow()
    }

    fun agree() = answer(true)?.let(launch) ?: Unit

    fun notNow() {
        answer(false)
    }

    private fun answer(agreed: Boolean): RoleConsent? = shown.value?.also {
        shown.value = null
        save(it, agreed)
    }
}

/**
 * A role that is held without agreement (given in Android's settings, or by an
 * older version) is explained at the next app open, before its data is used.
 * [asked] holds what was already asked since this open.
 */
fun heldRoleToExplain(
    phoneRoleHeld: Boolean,
    textsRoleHeld: Boolean,
    agreed: (RoleConsent) -> Boolean,
    asked: Set<RoleConsent>,
): RoleConsent? = buildList {
    if (phoneRoleHeld) add(RoleConsent.CALLS)
    if (textsRoleHeld) add(RoleConsent.TEXTS)
}.firstOrNull { it !in asked && !agreed(it) }

/**
 * [heldRoleToExplain] never opens over a call, a number about to be dialled, an
 * event being opened, the way-out question or the setup wizard, which has its
 * own step for it. It opens when they are gone.
 */
fun mayExplainHeldRole(
    callUp: Boolean,
    dialpadOpen: Boolean,
    eventWaiting: Boolean,
    wayOutOpen: Boolean,
    setupOpen: Boolean,
): Boolean = !callUp && !dialpadOpen && !eventWaiting && !wayOutOpen && !setupOpen

/** A dialog window, so it also shows above the settings sheet and full-screen surfaces. */
@Composable
fun RoleConsentDialog(consent: RoleConsent, onAgree: () -> Unit, onNotNow: () -> Unit) {
    val (title, body) = when (consent) {
        RoleConsent.CALLS -> R.string.role_consent_calls_title to R.string.role_consent_calls_body
        RoleConsent.TEXTS -> R.string.role_consent_texts_title to R.string.role_consent_texts_body
    }
    AlertDialog(
        // Back is the same as "Not now"; a stray tap outside does nothing.
        onDismissRequest = onNotNow,
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(stringResource(title)) },
        text = { Text(stringResource(body), Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            Button(onClick = onAgree, modifier = Modifier.testTag("role_consent_agree")) {
                Text(stringResource(R.string.role_consent_agree))
            }
        },
        dismissButton = {
            TextButton(onClick = onNotNow, modifier = Modifier.testTag("role_consent_not_now")) {
                Text(stringResource(R.string.role_consent_not_now))
            }
        },
    )
}

/** After "Not now" for a role that EvenSteven already has: the way to another app. */
@Composable
fun RoleWayOutDialog(consent: RoleConsent, onOpenSettings: () -> Unit, onClose: () -> Unit) {
    val body = when (consent) {
        RoleConsent.CALLS -> R.string.role_way_out_calls
        RoleConsent.TEXTS -> R.string.role_way_out_texts
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.role_way_out_title)) },
        text = { Text(stringResource(body), Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            Button(onClick = onOpenSettings, modifier = Modifier.testTag("role_way_out_settings")) {
                Text(stringResource(R.string.role_way_out_settings))
            }
        },
        dismissButton = {
            TextButton(onClick = onClose, modifier = Modifier.testTag("role_way_out_close")) {
                Text(stringResource(R.string.close))
            }
        },
    )
}
