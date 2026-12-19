package org.evensteven.phone.ui.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #49: deleting a SIP line must be a two-step action. The trash tap
 * on [SipAccountCard] only opens a confirmation dialog naming the line
 * (Cancel is the safe default; dismissing never deletes); the repository
 * delete runs only from the dialog's explicit Delete button.
 *
 * Host source guard in the CellularCallLifecycleOrderingTest pattern: the
 * card needs a Compose/Android runtime, and the behavioral click-path test
 * lives in androidTest (SipAccountCardDeleteConfirmTest).
 */
class SipAccountDeleteConfirmGuardTest {
    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt")
    ).first { it.exists() }.readText()

    @Test
    fun trashTapOnlyOpensConfirmationNeverDeletesDirectly() {
        assertTrue(
            "trash tap must not call onDeleteClick directly",
            !source.contains("onClick = { onDeleteClick(acc.id) }")
        )
        assertTrue(
            "trash tap must open the confirmation dialog state",
            source.contains("onClick = { showDeleteConfirm = true }")
        )
    }

    @Test
    fun confirmationNamesLineOffersCancelAndDeletesOnlyOnConfirm() {
        val confirm = source.substringAfter("if (showDeleteConfirm)")
        assertTrue("confirmation dialog must be an AlertDialog", confirm.contains("AlertDialog("))
        assertTrue(
            "dialog must name the line being deleted",
            confirm.contains("R.string.delete_line_message")
        )
        assertTrue("dialog must offer Cancel as the safe default", confirm.contains("R.string.cancel"))
        assertTrue("only the confirm button may delete", confirm.contains("onDeleteClick(acc.id)"))
        assertEquals(
            "exactly one delete call site may exist in the file (the confirm button)",
            1,
            source.split("onDeleteClick(acc.id)").size - 1
        )
        assertTrue(
            "dismissing must only close the dialog",
            confirm.contains("onDismissRequest = { showDeleteConfirm = false }")
        )
    }
}
