package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Contract test for [PushDistributorProvider] (#19 adoption).
 *
 * The settings UI discovers installed UnifiedPush distributors through this
 * contract instead of calling the Android package query itself, so the
 * contract must expose the full labelled list verbatim (the session-side
 * [PushUnifiedPushOps] only yields the first package). This suite pins the
 * shape any adapter implementation must preserve against a recording fake.
 */
class PushDistributorProviderContractTest {

    private class FakeDistributorProvider(
        private val distributors: List<PushDistributorInfo>,
    ) : PushDistributorProvider {
        val calls = mutableListOf<Unit>()

        override fun discoverDistributors(): List<PushDistributorInfo> {
            calls += Unit
            return distributors
        }
    }

    @Test
    fun discoveryContract_returnsTheInstalledListVerbatim() {
        val expected = listOf(
            PushDistributorInfo(packageName = "org.example.first", label = "First"),
            PushDistributorInfo(packageName = "org.example.second", label = "Second"),
        )
        val provider: PushDistributorProvider = FakeDistributorProvider(expected)

        val discovered = provider.discoverDistributors()

        assertEquals(expected, discovered)
        assertEquals(1, (provider as FakeDistributorProvider).calls.size)
    }

    @Test
    fun discoveryContract_labelsAndPackageNamesSurviveTheContract() {
        val provider: PushDistributorProvider = FakeDistributorProvider(
            listOf(PushDistributorInfo(packageName = "pkg", label = "Label"))
        )
        val first = provider.discoverDistributors().firstOrNull()
        assertEquals("pkg", first?.packageName)
        assertEquals("Label", first?.label)
    }

    @Test
    fun discoveryContract_emptyInstallIsAnEmptyList() {
        val provider: PushDistributorProvider = FakeDistributorProvider(emptyList())
        assertEquals(emptyList<PushDistributorInfo>(), provider.discoverDistributors())
    }
}
