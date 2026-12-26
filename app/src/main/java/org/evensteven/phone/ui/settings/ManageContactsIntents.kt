package org.evensteven.phone.ui.settings

import android.content.Intent
import android.provider.ContactsContract

/**
 * One unscoped manage-contacts intent spec. Deliberately has no package/component
 * fields: no package is ever forced on the intents.
 */
internal data class ManageContactsIntentSpec(val action: String, val categories: Set<String> = emptySet(), val dataUri: String? = null, val type: String? = null)

/**
 * #1382 manage-contacts hand-off specs, tried in order by the caller.
 *
 * Tester ES120 evidence: on Android 11 OnePlus the previous single ACTION_VIEW of
 * Contacts.CONTENT_URI no-ops (Settings stays visible) because app-context package
 * visibility hides the contacts app and the VIEW-directory entry may not be the
 * preferred handler; shell evidence shows one external OnePlus handler for both
 * MAIN + APP_CONTACTS and the typed VIEW directory intent. Hence:
 * - MAIN + CATEGORY_APP_CONTACTS is the canonical open-contacts-app entry, tried first;
 * - typed VIEW of the contacts directory is the fallback: its dataUri literal equals
 *   ContactsContract.Contacts.CONTENT_URI ("content://com.android.contacts/contacts")
 *   and its type is ContactsContract.Contacts.CONTENT_TYPE.
 * Each spec is tried in order by the caller, which stops at the first spec whose
 * intent resolves and launches.
 */
internal fun manageContactsSpecs(): List<ManageContactsIntentSpec> = listOf(
  ManageContactsIntentSpec(Intent.ACTION_MAIN, setOf(Intent.CATEGORY_APP_CONTACTS)),
  ManageContactsIntentSpec(Intent.ACTION_VIEW, dataUri = "content://com.android.contacts/contacts", type = ContactsContract.Contacts.CONTENT_TYPE),
)
