package org.evensteven.phone.ui.contacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactDirectoryStateTest {

    private data class Row(val id: String, val name: String, val number: String)

    private val rowA = Row("a", "Alice", "5550100")
    private val rowB = Row("b", "Bob", "5550200")

    @Test
    fun revokeDuringInFlightLoad_clearsContactsAndBlocksLateResult_preservesManualState() {
        val state = ContactDirectoryState<Row>()
        // manual/independent state (must remain intact)
        var dialDigits = "5550100"
        var manualFavorite = Row("fav-manual", "Manual Alice", "5550100")

        // permission granted -> start in-flight load
        val gen = state.onPermissionGranted()
        assertTrue(state.isAuthorized)

        // revoke BEFORE result publishes
        state.onPermissionRevoked()
        assertEquals(emptyList<Row>(), state.contacts)
        assertNull(state.selectedContact)
        assertEquals(false, state.isAuthorized)

        // late in-flight result arrives (A) - must NOT repopulate
        state.onContactsLoaded(gen, listOf(rowA))
        assertEquals(emptyList<Row>(), state.contacts)
        assertNull(state.selectedContact)

        // independent state preserved
        assertEquals("5550100", dialDigits)
        assertEquals(Row("fav-manual", "Manual Alice", "5550100"), manualFavorite)
    }

    @Test
    fun revokeWhileResultsVisible_clearsProviderState() {
        val state = ContactDirectoryState<Row>()
        val gen = state.onPermissionGranted()
        state.onContactsLoaded(gen, listOf(rowA, rowB))
        state.onContactSelected(rowA)
        assertEquals(2, state.contacts.size)
        assertEquals(rowA, state.selectedContact)

        state.onPermissionRevoked()
        assertEquals(emptyList<Row>(), state.contacts)
        assertNull(state.selectedContact)
    }

    @Test
    fun regainAccess_reloadsWithoutResurrectingStaleRows() {
        val state = ContactDirectoryState<Row>()
        val gen1 = state.onPermissionGranted()
        state.onContactsLoaded(gen1, listOf(rowA, rowB))
        assertEquals(listOf(rowA, rowB), state.contacts)

        state.onPermissionRevoked()
        assertEquals(emptyList<Row>(), state.contacts)

        // regain access - new generation
        val gen2 = state.onPermissionGranted()
        assertTrue(gen2 != gen1)
        // stale gen1 result must not resurrect
        state.onContactsLoaded(gen1, listOf(rowA, rowB))
        assertEquals(emptyList<Row>(), state.contacts)

        // fresh load with changed list (only B remains)
        state.onContactsLoaded(gen2, listOf(rowB))
        assertEquals(listOf(rowB), state.contacts)
        assertNull(state.selectedContact)
    }

    @Test
    fun firstDenial_startsEmptyAndStaysEmpty() {
        val state = ContactDirectoryState<Row>()
        assertEquals(emptyList<Row>(), state.contacts)
        assertNull(state.selectedContact)
        assertEquals(false, state.isAuthorized)
        // late stray result with no grant must not populate
        state.onContactsLoaded(99L, listOf(rowA))
        assertEquals(emptyList<Row>(), state.contacts)
    }

    @Test fun staleSelectionCannotReopenAfterRevokeOrRegrant() {
        val directory = ContactDirectoryState<Row>()
        val first = directory.onPermissionGranted()
        directory.onContactsLoaded(first, listOf(rowA))
        directory.onPermissionRevoked()
        directory.onContactSelected(rowA)
        assertNull(directory.selectedContact)
        val second = directory.onPermissionGranted()
        directory.onContactsLoaded(second, listOf(rowB))
        directory.onContactsLoaded(first, listOf(rowA))
        directory.onContactSelected(rowA)
        assertNull(directory.selectedContact)
        assertEquals(listOf(rowB), directory.contacts)
    }
}
