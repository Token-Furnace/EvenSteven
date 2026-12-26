package org.evensteven.phone.screening

/**
 * Shared Worker A/B contract for PhoneBlock setup (issue #1365).
 *
 * Contract (frozen):
 * - Provider id is [PROVIDER_ID] (`phoneblock`).
 * - The API key is stored only in encrypted storage ([org.evensteven.phone.data.PhoneBlockKeyStore]);
 *   it is never held in settings, plain SharedPreferences, logs, or UI state.
 * - Verification state exposes success/failure only; it never exposes the key or the user name.
 * - Clearing resets both the stored key and the setup state.
 */
sealed interface PhoneBlockSetupState {
    /** Nothing entered yet. */
    data object Idle : PhoneBlockSetupState

    /** User is reading setup guidance. */
    data object Guide : PhoneBlockSetupState

    /** User is entering/pasting a key. */
    data object Pasting : PhoneBlockSetupState

    /** The key is being verified against PhoneBlock. */
    data object Verifying : PhoneBlockSetupState

    /** The key was verified successfully. No key or user name is exposed. */
    data object Ok : PhoneBlockSetupState

    /** The key was rejected or could not be accepted. No key is exposed. */
    data class Invalid(val reason: String? = null) : PhoneBlockSetupState

    /** Stored key and setup state were cleared. */
    data object Cleared : PhoneBlockSetupState

    companion object {
        /** Stable provider identifier shared by Worker A and Worker B. */
        const val PROVIDER_ID: String = "phoneblock"

        /**
         * State to apply after clearing. Callers must also clear the encrypted key store;
         * this helper keeps the reset target in one place for both workers.
         */
        fun cleared(): PhoneBlockSetupState = Cleared

        /** Initial state for a fresh setup flow. */
        fun reset(): PhoneBlockSetupState = Idle
    }
}

/**
 * Applies the clear/reset contract: clears the encrypted key and returns the cleared state.
 * Use this so key removal and state reset cannot drift apart.
 */
fun clearPhoneBlockSetup(clearKey: () -> Unit): PhoneBlockSetupState {
    clearKey()
    return PhoneBlockSetupState.cleared()
}
