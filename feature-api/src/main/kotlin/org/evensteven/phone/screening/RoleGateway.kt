package org.evensteven.phone.screening

/**
 * Minimal platform surface for role operations (Issue #35).
 * Implemented over RoleManager on SDK 29+; faked in JVM tests.
 * [sdkInt] is informational only at the API 33 floor (#851): no gate reads it.
 */
interface RoleGateway {
    val sdkInt: Int
    fun isRoleAvailable(role: String): Boolean
    fun isRoleHeld(role: String): Boolean

    /** Platform request intent, or null when it cannot be created. */
    fun createRequestIntent(role: String): Any?
}
