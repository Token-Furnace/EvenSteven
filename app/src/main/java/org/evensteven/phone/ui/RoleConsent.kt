package org.evensteven.phone.ui

import android.content.Context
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
 * A role request is launched only by [agree]. [notNow] requests nothing, and the
 * next tap explains again. The answer is saved: who agreed to every held role has
 * read the text and needs no pop-up, see [heldRoleNotice].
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

/** Remembers, once for all roles, that the information pop-up was shown. */
object HeldRoleNoticeStore {
    private const val PREFS = "held_role_notice"
    private const val SHOWN = "shown"

    /** Lives as long as the process, so a pop-up restored after process death is known. */
    val process: String = java.util.UUID.randomUUID().toString()

    fun shown(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(SHOWN, false)

    // commit(): the process may end right after the pop-up appeared.
    fun markShown(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(SHOWN, true).commit()
    }
}

/**
 * The roles the information pop-up names, or none when it must not open. It is
 * shown once ever, and not to someone who tapped Agree for every held role.
 */
fun heldRoleNotice(
    mayExplain: Boolean,
    shownBefore: Boolean,
    held: Set<RoleConsent>,
    agreedOnScreen: (RoleConsent) -> Boolean,
): Set<RoleConsent> = if (!mayExplain || shownBefore || held.all(agreedOnScreen)) emptySet() else held

/** An open pop-up survives rotation, but not the end of the process that showed it. */
fun heldRoleNoticeOpen(openedIn: String?, process: String): Boolean = openedIn == process

/**
 * The information pop-up is never on screen over a call, a number about to be
 * dialled, an event being opened, a text that was not saved, an Agree / Not now
 * screen or the setup guide
 * and its page. A guide that stood aside for a call is still owed: it returns at
 * the next start and the pop-up comes after it. Otherwise the pop-up appears as
 * soon as these are gone, in the same start. It also waits for the search for
 * texts that were not saved ([heldTextsChecked]), because they come first.
 */
fun mayExplainHeldRole(
    callUp: Boolean,
    dialpadOpen: Boolean,
    eventWaiting: Boolean,
    consentOpen: Boolean,
    setupVisible: Boolean,
    setupOwed: Boolean,
    heldTextsChecked: Boolean,
): Boolean = heldTextsChecked &&
    !callUp && !dialpadOpen && !eventWaiting && !consentOpen && !setupVisible && !setupOwed

/** For a role chosen in Android: the choice was the yes, so Close decides nothing. */
@Composable
fun HeldRoleInfoDialog(roles: Set<RoleConsent>, onClose: () -> Unit) {
    val (title, body) = when (roles) {
        setOf(RoleConsent.CALLS) -> R.string.role_held_calls_title to R.string.role_held_calls_body
        setOf(RoleConsent.TEXTS) -> R.string.role_held_texts_title to R.string.role_held_texts_body
        else -> R.string.role_held_both_title to R.string.role_held_both_body
    }
    AlertDialog(
        onDismissRequest = onClose,
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(stringResource(title)) },
        text = { Text(stringResource(body), Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            Button(onClick = onClose, modifier = Modifier.testTag("role_held_close")) {
                Text(stringResource(R.string.close))
            }
        },
    )
}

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
