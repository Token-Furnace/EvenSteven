package org.evensteven.phone.ui.contacts

import org.evensteven.phone.model.DeviceContact

/**
 * Edit/add intent for a contact. Pure data built from model types only;
 * the UI boundary turns it into an Android intent.
 *
 * [AddNew.name] is null when the contact name is blank or exactly equals the
 * phone number; otherwise it is the name as-is.
 */
sealed interface ContactEditAction {
    data class EditExisting(val contactId: Long) : ContactEditAction
    data class AddNew(val phone: String, val name: String?) : ContactEditAction
}

/** Send an SMS to [number], as-is. Encoding happens at the Android boundary. */
data class SmsAction(val number: String)

/** Copy [number] to the clipboard; [label] is exactly `phone` (legacy clip label). */
data class CopyNumberAction(val label: String, val number: String)

/** Add a favorite with [name] and [number] as-is. */
data class FavoriteAction(val name: String, val number: String)

/**
 * Maps a [DeviceContact] to its card actions. No validation is performed:
 * blank names/numbers are passed through as-is, except for the [ContactEditAction.AddNew]
 * name rule documented above. A non-null contactId (including `0L`) means edit.
 */
object ContactActionMapping {

    fun editAction(contact: DeviceContact): ContactEditAction {
        val contactId = contact.contactId
        return if (contactId != null) {
            ContactEditAction.EditExisting(contactId)
        } else {
            ContactEditAction.AddNew(
                phone = contact.number,
                name = if (contact.name.isBlank() || contact.name == contact.number) {
                    null
                } else {
                    contact.name
                }
            )
        }
    }

    fun smsAction(contact: DeviceContact): SmsAction = SmsAction(number = contact.number)

    fun copyAction(contact: DeviceContact): CopyNumberAction =
        CopyNumberAction(label = "phone", number = contact.number)

    fun favoriteAction(contact: DeviceContact): FavoriteAction =
        FavoriteAction(name = contact.name, number = contact.number)
}
