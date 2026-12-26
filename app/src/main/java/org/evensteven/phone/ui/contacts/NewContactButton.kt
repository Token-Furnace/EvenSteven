package org.evensteven.phone.ui.contacts

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.ContactsContract
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.evensteven.phone.R

/**
 * Steve decision #1382: this phone app is not a contact manager — no own editor,
 * no contact writes and no WRITE_CONTACTS. Tapping hands off to the user's
 * DEFAULT contacts app with [ContactsContract.Intents.Insert.ACTION]
 * (android.intent.action.INSERT) so the new contact is created there. The target
 * is never forced: no setPackage/setClassName/component, and the intent carries
 * no extras — only the RawContacts type the existing card hand-off already uses,
 * so contacts apps that filter INSERT by mime type still resolve. Return-and-refresh
 * after the hand-off is the caller's lifecycle concern
 * (onResume/observer), not this button's.
 *
 * The button is greyed out when no installed app can insert a contact
 * (AGENTS.md: a phone that cannot do a feature shows it greyed out at run time
 * instead of getting a separate build). The launch itself is wrapped in
 * runCatching, so a missing contacts app (ActivityNotFoundException) can never
 * crash the tap even if the resolution check ever disagrees with the system.
 */
@Composable
internal fun NewContactButton(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val canInsertContact = remember(context) { resolvesInsertContact(context) }

    Button(
        onClick = {
            val insert = newContactIntent()
            runCatching { context.startActivity(insert) }
        },
        enabled = canInsertContact,
        modifier = modifier
    ) {
        Text(stringResource(R.string.contacts_new_contact))
    }
}

/**
 * Plain insert intent shared by the click and the resolution check (they must
 * match, or the check can grey out a button whose click would have worked).
 * Type mirrors ContactCardSheet's insert hand-off; no package, no extras.
 */
private fun newContactIntent(): Intent =
    Intent(ContactsContract.Intents.Insert.ACTION).setType(ContactsContract.RawContacts.CONTENT_TYPE)

/** Cheap resolution cache keyed on the context: true when some app can create a contact. */
private fun resolvesInsertContact(context: Context): Boolean = runCatching {
    val insert = newContactIntent()
    val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.packageManager.queryIntentActivities(insert, PackageManager.ResolveInfoFlags.of(0L))
    } else {
        @Suppress("DEPRECATION")
        context.packageManager.queryIntentActivities(insert, 0)
    }
    matches.isNotEmpty()
}.getOrDefault(false)
