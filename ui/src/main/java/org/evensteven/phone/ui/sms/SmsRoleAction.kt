package org.evensteven.phone.ui.sms

/** What the SMS-role offer should do (proof flavor only; mirrors screening). */
enum class SmsRoleAction {
    UNAVAILABLE,
    ALREADY_HELD,
    REQUEST_SMS,
    OPEN_DEFAULT_APPS_SETTINGS,
}
