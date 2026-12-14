package org.evensteven.phone.screening

/**
 * Minimal platform surface for role operations (Issue #35).
 * Implemented over RoleManager on SDK 29+; faked in JVM tests.
 */
interface RoleGateway {
    val sdkInt: Int
    fun isRoleAvailable(role: String): Boolean
    fun isRoleHeld(role: String): Boolean

    /** Platform request intent, or null when it cannot be created. */
    fun createRequestIntent(role: String): Any?
}

enum class ScreeningOptInState { UNSUPPORTED, DENIED, GRANTED }

/**
 * Independent CALL_SCREENING role opt-in helper.
 *
 * - SDK 29+ only: below that (or when the role is unavailable) the state is
 *   [ScreeningOptInState.UNSUPPORTED] and no intent is ever produced.
 * - Never launches anything by itself: [requestIntent] is only called after an
 *   explicit user tap, and it returns null when unsupported or already granted.
 * - The caller rechecks with [onActivityResult] after the role dialog and with
 *   [onResume] when the screen resumes.
 * - The phone/SMS/dialer roles are separate system roles: holding or losing
 *   them never changes the screening state (and vice versa).
 * - Requests no permission: the role dialog is the only mechanism.
 */
class ScreeningRoleOptIn(private val gateway: RoleGateway) {

    val isSupported: Boolean
        get() = gateway.sdkInt >= MIN_SDK && gateway.isRoleAvailable(ROLE_CALL_SCREENING)

    fun state(): ScreeningOptInState = when {
        !isSupported -> ScreeningOptInState.UNSUPPORTED
        gateway.isRoleHeld(ROLE_CALL_SCREENING) -> ScreeningOptInState.GRANTED
        else -> ScreeningOptInState.DENIED
    }

    /** Intent for an explicit tap only; null when unsupported or already granted. */
    fun requestIntent(): Any? {
        if (!isSupported) return null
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
