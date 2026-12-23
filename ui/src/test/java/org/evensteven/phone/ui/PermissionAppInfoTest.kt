package org.evensteven.phone.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #981: App info opens only when Android showed no dialog. */
class PermissionAppInfoTest {
    private val p = setOf("contacts")
    private val none = emptySet<String>()

    private fun open(denied: Set<String>, before: Set<String>, after: Set<String>) =
        MainPermissionDecisions.shouldOpenAppInfo(denied, before, after)

    @Test
    fun permanentlyDeniedOpensAppInfo() = assertTrue(open(p, none, none))

    @Test
    fun firstDenialStaysInApp() = assertFalse(open(p, none, p))

    @Test
    fun secondDenialStaysInApp() = assertFalse(open(p, p, none))

    @Test
    fun grantedStaysInApp() = assertFalse(open(none, none, none))
}
