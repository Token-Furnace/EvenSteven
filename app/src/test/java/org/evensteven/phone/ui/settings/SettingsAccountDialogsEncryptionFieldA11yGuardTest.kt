package org.evensteven.phone.ui.settings

import java.io.File
import java.util.regex.Pattern
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1615 source guard for the Media encryption field's screen-reader
 * name: the invisible matchParentSize overlay that opens the menu is the
 * screen reader's stop for the readOnly field, so it must carry the field's
 * name plus the chosen value ("Media encryption: SRTP") as its
 * contentDescription, and the field's own label string alone while no
 * value is chosen (policy review). Activating the clickable opens the
 * encryption menu, whose items keep their names.
 */
class SettingsAccountDialogsEncryptionFieldA11yGuardTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/settings/SettingsAccountDialogs.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/settings/SettingsAccountDialogs.kt")
    ).first { it.exists() }.readText()

    @Test
    fun encryptionOverlayCarriesFieldNameAndValueAsContentDescription() {
        val overlayBlock = source.substringAfter(".clickable { encryptionMenuExpanded = true }")
            .substringBefore("DropdownMenu(")
        assertTrue(
            "the encryption menu overlay must set a contentDescription in semantics",
            overlayBlock.contains(".semantics {") && overlayBlock.contains("contentDescription = encryptionFieldDescription")
        )
        assertTrue(
            "the description must sit after the clickable on the overlay modifier chain",
            source.indexOf(".clickable { encryptionMenuExpanded = true }") <
                source.indexOf("contentDescription = encryptionFieldDescription")
        )
    }

    @Test
    fun descriptionJoinsLabelAndChosenValueWithLabelValueFormat() {
        val fieldBlock = source.substringBefore(".clickable { encryptionMenuExpanded = true }")
        assertTrue(
            "the field label must be captured from R.string.media_encryption_label",
            fieldBlock.contains("val encryptionFieldLabel = stringResource(R.string.media_encryption_label)")
        )
        assertTrue(
            "the chosen value must be resolved through sipMediaEncryptionLabelRes",
            fieldBlock.contains(
                "val encryptionValueText = mediaEncryption?.let { stringResource(sipMediaEncryptionLabelRes(it.labelKey)) }.orEmpty()"
            )
        )
        assertTrue(
            "name plus value must be joined with R.string.label_value_format",
            fieldBlock.contains("stringResource(R.string.label_value_format, encryptionFieldLabel, encryptionValueText)")
        )
        assertTrue(
            "the plain label alone must be the description while no value is chosen",
            fieldBlock.contains("val encryptionFieldDescription = if (encryptionValueText.isEmpty()) {")
                    && fieldBlock.contains("} else {")
        )
    }

    @Test
    fun fieldValueStillReadsTheChosenEncryptionLabel() {
        assertTrue(
            "the readOnly field must keep showing the chosen encryption label as its value",
            Pattern.compile("value = encryptionValueText,").matcher(source).find()
        )
    }
}
