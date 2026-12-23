package org.evensteven.phone.spamlist

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.TextsChoice

/**
 * ES-SMS23 repair item 4: the all-lines default selector round-trip
 * UI -> store -> resolver -> delivery through ONE shared resolver.
 */
class TextsAllLineDefaultRoundTripTest {

    private fun mainFile(relative: String): String = listOf(
        File("src/main/$relative"),
        File("app/src/main/$relative"),
        File("../app/src/main/$relative"),
    ).first { it.exists() }.readText()

    @Test
    fun uiWiresAllLineDefaultThroughRepositorySetter() {
        val source = mainFile("java/org/evensteven/phone/ui/settings/SettingsSpamListsSection.kt")
        assertTrue(source.contains("onSetAllLineDefault = { choice -> repo.setAllLineDefault(choice) }"))
        assertTrue(source.contains("testTag(\"spam_list_texts_all_default\")"))
        assertTrue(source.contains("enabled = textsGate"))
    }

    @Test
    fun storeResolverRoundTripWarnsEveryListWithoutCell() {
        // store write through the UI's setter lands sms_texts_all_default ...
        val repo = TextsChoiceWrongTypePrefsTest().repo(emptyMap())
        repo.setAllLineDefault(TextsChoice.WARN)
        assertEquals(TextsChoice.WARN, repo.allLineDefault())
        // ... the shared resolver inherits it for any list without its own cell ...
        assertEquals(TextsChoice.WARN, repo.effectiveTextsChoiceFor(1, "no-cell-list"))
        assertEquals(TextsChoice.WARN, repo.effectiveTextsChoiceFor(null, "no-cell-list"))
        // ... and a per-list cell still beats it.
        repo.setTextsChoice("own-cell", TextsChoice.MOVE_TO_BLOCKED)
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, repo.effectiveTextsChoiceFor(1, "own-cell"))
        assertEquals(TextsChoice.WARN, repo.effectiveTextsChoiceFor(1, "no-cell-list"))
    }

    @Test
    fun deliveryUsesTheSameSharedResolver() {
        val source = listOf(
            File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt"),
            File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt"),
            File("../app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt"),
        ).first { it.exists() }.readText()
        val scan = source.substringAfter("internal fun textsScan(")
            .substringBefore("private fun textsChoiceFrom(")
        assertTrue(scan.contains("effectiveTextsChoiceFor(subscriptionId, list.id)"))
    }
}
