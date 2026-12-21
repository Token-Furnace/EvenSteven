package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the pure parts of [UnifiedPushProtocol] in this Android
 * adapter module: the wire-constant aliases and the two extracted pure
 * helpers ([selectDistributors], [shouldSendBroadcast]) that the Android
 * entry points delegate to. No Context, PackageManager, Intent or
 * PendingIntent is touched, so these run on the stub android.jar.
 *
 * The `UnifiedPushConstants` values themselves are the wire contract
 * shared with distributors; pinning the exact strings here catches alias
 * drift in this module independently of their use in `:feature-push`.
 */
class UnifiedPushProtocolTest {

    private fun info(packageName: String, label: String) =
        PushDistributorInfo(packageName = packageName, label = label)

    // -- Wire constants: alias must equal :feature-push and the exact wire string.

    @Test
    fun actionConstantsMatchUnifiedPushWireValues() {
        assertEquals(UnifiedPushConstants.ACTION_REGISTER, UnifiedPushProtocol.ACTION_REGISTER)
        assertEquals("org.unifiedpush.android.distributor.REGISTER", UnifiedPushProtocol.ACTION_REGISTER)
        assertEquals(UnifiedPushConstants.ACTION_UNREGISTER, UnifiedPushProtocol.ACTION_UNREGISTER)
        assertEquals("org.unifiedpush.android.distributor.UNREGISTER", UnifiedPushProtocol.ACTION_UNREGISTER)
        assertEquals(UnifiedPushConstants.ACTION_NEW_ENDPOINT, UnifiedPushProtocol.ACTION_NEW_ENDPOINT)
        assertEquals("org.unifiedpush.android.connector.NEW_ENDPOINT", UnifiedPushProtocol.ACTION_NEW_ENDPOINT)
        assertEquals(
            UnifiedPushConstants.ACTION_REGISTRATION_FAILED,
            UnifiedPushProtocol.ACTION_REGISTRATION_FAILED,
        )
        assertEquals(
            "org.unifiedpush.android.connector.REGISTRATION_FAILED",
            UnifiedPushProtocol.ACTION_REGISTRATION_FAILED,
        )
        assertEquals(UnifiedPushConstants.ACTION_UNREGISTERED, UnifiedPushProtocol.ACTION_UNREGISTERED)
        assertEquals("org.unifiedpush.android.connector.UNREGISTERED", UnifiedPushProtocol.ACTION_UNREGISTERED)
        assertEquals(UnifiedPushConstants.ACTION_MESSAGE, UnifiedPushProtocol.ACTION_MESSAGE)
        assertEquals("org.unifiedpush.android.connector.MESSAGE", UnifiedPushProtocol.ACTION_MESSAGE)
    }

    @Test
    fun extraConstantsMatchUnifiedPushWireValues() {
        assertEquals(UnifiedPushConstants.EXTRA_APPLICATION, UnifiedPushProtocol.EXTRA_APPLICATION)
        assertEquals("application", UnifiedPushProtocol.EXTRA_APPLICATION)
        assertEquals(UnifiedPushConstants.EXTRA_TOKEN, UnifiedPushProtocol.EXTRA_TOKEN)
        assertEquals("token", UnifiedPushProtocol.EXTRA_TOKEN)
        assertEquals(UnifiedPushConstants.EXTRA_ENDPOINT, UnifiedPushProtocol.EXTRA_ENDPOINT)
        assertEquals("endpoint", UnifiedPushProtocol.EXTRA_ENDPOINT)
        assertEquals(UnifiedPushConstants.EXTRA_MESSAGE, UnifiedPushProtocol.EXTRA_MESSAGE)
        assertEquals("message", UnifiedPushProtocol.EXTRA_MESSAGE)
        assertEquals(UnifiedPushConstants.EXTRA_BYTES_MESSAGE, UnifiedPushProtocol.EXTRA_BYTES_MESSAGE)
        assertEquals("bytesMessage", UnifiedPushProtocol.EXTRA_BYTES_MESSAGE)
        assertEquals(UnifiedPushConstants.EXTRA_PI, UnifiedPushProtocol.EXTRA_PI)
        assertEquals("pi", UnifiedPushProtocol.EXTRA_PI)
        assertEquals(UnifiedPushConstants.EXTRA_FEATURES, UnifiedPushProtocol.EXTRA_FEATURES)
        assertEquals("features", UnifiedPushProtocol.EXTRA_FEATURES)
        assertEquals(
            UnifiedPushConstants.EXTRA_MESSAGE_FOR_DISTRIB,
            UnifiedPushProtocol.EXTRA_MESSAGE_FOR_DISTRIB,
        )
        // Historical wire quirk: MESSAGE_FOR_DISTRIB shares the "message" key.
        assertEquals("message", UnifiedPushProtocol.EXTRA_MESSAGE_FOR_DISTRIB)
        assertEquals(UnifiedPushProtocol.EXTRA_MESSAGE, UnifiedPushProtocol.EXTRA_MESSAGE_FOR_DISTRIB)
    }

    // -- selectDistributors: filter own package, dedup by package, sort by label.

    @Test
    fun selectDistributors_excludesOwnPackage() {
        val result = selectDistributors(
            candidates = listOf(
                info("org.evensteven.phone", "EvenSteven"),
                info("org.ntfy.distributor", "ntfy"),
            ),
            ownPackageName = "org.evensteven.phone",
        )

        assertEquals(listOf(info("org.ntfy.distributor", "ntfy")), result)
    }

    @Test
    fun selectDistributors_ownPackageExclusionIsExactMatch() {
        // Production comparison is `!=` on the package name: a differently
        // cased package is a different package and is kept.
        val result = selectDistributors(
            candidates = listOf(info("Org.EvenSteven.Phone", "Lookalike")),
            ownPackageName = "org.evensteven.phone",
        )

        assertEquals(listOf(info("Org.EvenSteven.Phone", "Lookalike")), result)
    }

    @Test
    fun selectDistributors_deduplicatesByPackageKeepingFirstLabel() {
        val result = selectDistributors(
            candidates = listOf(
                info("org.example.push", "Zebra label"),
                info("org.example.push", "Alpha label"),
                info("org.other.push", "Other"),
            ),
            ownPackageName = "org.evensteven.phone",
        )

        assertEquals(2, result.size)
        // distinctBy runs before sorting, so the first label for a package wins.
        assertEquals("Zebra label", result.single { it.packageName == "org.example.push" }.label)
    }

    @Test
    fun selectDistributors_sortsByLowercasedLabel() {
        val result = selectDistributors(
            candidates = listOf(
                info("org.example.banana", "banana"),
                info("org.example.cherry", "cherry"),
                info("org.example.apple", "Apple"),
            ),
            ownPackageName = "org.evensteven.phone",
        )

        assertEquals(
            listOf("org.example.apple", "org.example.banana", "org.example.cherry"),
            result.map { it.packageName },
        )
    }

    @Test
    fun selectDistributors_emptyAndOnlyOwnPackageYieldEmpty() {
        assertTrue(selectDistributors(emptyList(), ownPackageName = "org.evensteven.phone").isEmpty())
        assertTrue(
            selectDistributors(
                candidates = listOf(info("org.evensteven.phone", "EvenSteven")),
                ownPackageName = "org.evensteven.phone",
            ).isEmpty(),
        )
    }

    @Test
    fun selectDistributors_equalLowercasedLabelsKeepInputOrder() {
        // List.sortedBy is stable: equal keys retain their original order.
        val result = selectDistributors(
            candidates = listOf(
                info("org.example.b", "Same"),
                info("org.example.a", "same"),
            ),
            ownPackageName = "org.evensteven.phone",
        )

        assertEquals(listOf("org.example.b", "org.example.a"), result.map { it.packageName })
    }

    // -- shouldSendBroadcast: both distributor package and token must be non-blank.

    @Test
    fun shouldSendBroadcast_trueOnlyWhenPackageAndTokenNonBlank() {
        assertTrue(shouldSendBroadcast("org.ntfy.distributor", "token-1"))
        assertFalse(shouldSendBroadcast("", "token-1"))
        assertFalse(shouldSendBroadcast("org.ntfy.distributor", ""))
        assertFalse(shouldSendBroadcast("", ""))
    }

    @Test
    fun shouldSendBroadcast_whitespaceOnlyCountsAsBlank() {
        assertFalse(shouldSendBroadcast("   ", "token-1"))
        assertFalse(shouldSendBroadcast("org.ntfy.distributor", " \t\n"))
    }

    @Test
    fun shouldSendBroadcast_paddedNonBlankValuesStillSend() {
        // isNotBlank does not trim: padded values pass the guard exactly as
        // production sends them. Pins current behaviour, not an ideal.
        assertTrue(shouldSendBroadcast(" org.ntfy.distributor ", " token-1 "))
    }
}
