package org.evensteven.phone.screening

enum class ScreeningOptInState {
    /** SDK below 29: no screening role exists. */
    UNSUPPORTED,

    /** Role available (or reported available) but not held: requestable in-app. */
    DENIED,

    /**
     * SDK supported and role not held, but RoleManager reports the role as
     * unavailable (Samsung: isRoleAvailable=false while grantable). The
     * in-app request intent must not be created; grant via system settings.
     * Mirrors OPEN_DEFAULT_APPS_SETTINGS in the app-layer decision.
     */
    DENIED_VIA_SETTINGS,

    /** Role held, regardless of reported availability. */
    GRANTED
}

/**
 * Independent CALL_SCREENING role opt-in helper.
 *
 * - SDK 29+ only: below that the state is [ScreeningOptInState.UNSUPPORTED]
 *   and no intent is ever produced. Held wins over availability (Samsung
 *   reports isRoleAvailable=false for a held/grantable role).
 * - Never launches anything by itself: [requestIntent] is only called after an
 *   explicit user tap, and it returns null when unsupported, unavailable
 *   or already granted.
 * - The caller rechecks with [onActivityResult] after the role dialog and with
 *   [onResume] when the screen resumes.
 * - The phone/SMS/dialer roles are separate system roles: holding or losing
 *   them never changes the screening state (and vice versa).
 * - Requests no permission: the role dialog is the only mechanism.
 */
class ScreeningRoleOptIn(private val gateway: RoleGateway) {

    /** SDK-level support only; availability is reported separately in [state]. */
    val isSupported: Boolean
        get() = gateway.sdkInt >= MIN_SDK

    fun state(): ScreeningOptInState = when {
        !isSupported -> ScreeningOptInState.UNSUPPORTED
        gateway.isRoleHeld(ROLE_CALL_SCREENING) -> ScreeningOptInState.GRANTED
        gateway.isRoleAvailable(ROLE_CALL_SCREENING) -> ScreeningOptInState.DENIED
        else -> ScreeningOptInState.DENIED_VIA_SETTINGS
    }

    /**
     * Intent for an explicit tap only; null when unsupported, unavailable
     * (never create a request intent the platform reports as unavailable)
     * or already granted.
     */
    fun requestIntent(): Any? {
        if (!isSupported) return null
        if (!gateway.isRoleAvailable(ROLE_CALL_SCREENING)) return null
        if (gateway.isRoleHeld(ROLE_CALL_SCREENING)) return null
        return gateway.createRequestIntent(ROLE_CALL_SCREENING)
    }

    /** Recheck after the role activity returns. */
    fun onActivityResult(): ScreeningOptInState = state()

    /** Recheck when the screen resumes (role may have been revoked elsewhere). */
    fun onResume(): ScreeningOptInState = state()

    fun dialerRoleHeld(): Boolean = gateway.isRoleHeld(ROLE_DIALER)

    /**
     * Default phone app role. On Android this is the DIALER role holder
     * (RoleManager has no separate ROLE_PHONE), so it mirrors [dialerRoleHeld]
     * and is independent of [state].
     */
    fun phoneRoleHeld(): Boolean = gateway.isRoleHeld(ROLE_DIALER)

    fun smsRoleHeld(): Boolean = gateway.isRoleHeld(ROLE_SMS)

    companion object {
        const val MIN_SDK = 29
        const val ROLE_CALL_SCREENING = "android.app.role.CALL_SCREENING"
        const val ROLE_DIALER = "android.app.role.DIALER"
        const val ROLE_SMS = "android.app.role.SMS"
    }
}
