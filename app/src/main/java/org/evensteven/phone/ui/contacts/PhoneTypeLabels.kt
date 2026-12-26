package org.evensteven.phone.ui.contacts

import android.provider.ContactsContract.CommonDataKinds.Phone

/**
 * A pure, testable subset of [Phone.getTypeLabel]; resources are unavailable in unit tests.
 * The loader falls back to the bare number when this returns null. This mapping never throws.
 */
object PhoneTypeLabels {
    fun labelFor(type: Int, customLabel: String?): String? = when (type) {
        Phone.TYPE_CUSTOM -> customLabel.trimmedOrNull()
        Phone.TYPE_HOME -> "Home"
        Phone.TYPE_MOBILE -> "Mobile"
        Phone.TYPE_WORK -> "Work"
        Phone.TYPE_FAX_WORK -> "Work fax"
        Phone.TYPE_FAX_HOME -> "Home fax"
        Phone.TYPE_PAGER -> "Pager"
        Phone.TYPE_CAR -> "Car"
        Phone.TYPE_COMPANY_MAIN -> "Company"
        Phone.TYPE_WORK_MOBILE -> "Work mobile"
        Phone.TYPE_WORK_PAGER -> "Work pager"
        Phone.TYPE_ASSISTANT -> "Assistant"
        Phone.TYPE_MMS -> "MMS"
        Phone.TYPE_OTHER -> "Other"
        else -> customLabel.trimmedOrNull()
    }

    private fun String?.trimmedOrNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }
}
