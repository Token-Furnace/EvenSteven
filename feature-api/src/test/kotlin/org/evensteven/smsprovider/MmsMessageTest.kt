package org.evensteven.smsprovider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Model and pure-validation tests for the issue #42 MMS slice: typed parts,
 * opaque locators, headers and the size/part caps.
 */
class MmsMessageTest {

    private val limits = MmsLimits(
        maxMessageBytes = 1_000,
        maxPartBytes = 400,
        maxParts = 4,
    )

    private fun textPart(size: Long = 10): MmsPart =
        MmsPart(MmsPartType.TEXT, "text/plain", size, text = "hello")

    private fun imagePart(size: Long = 20): MmsPart =
        MmsPart(
            MmsPartType.IMAGE,
            "image/jpeg",
            size,
            name = "photo.jpg",
            location = "content://mms/part/1",
        )

    private fun headers(
        recipients: List<String> = listOf("recipient-1"),
    ): MmsHeaders = MmsHeaders(recipientIds = recipients)

    @Test
    fun validMessagePassesAndAccountsEveryPart() {
        val validation = validateMms(
            listOf(textPart(10), imagePart(20)), headers(), limits)

        assertTrue(validation.isValid)
        assertTrue(validation.failures.isEmpty())
        assertEquals(30L, validation.totalBytes)
        assertNull(validation.primaryFailure)
    }

    @Test
    fun noPartsIsRefused() {
        val validation = validateMms(emptyList(), headers(), limits)

        assertFalse(validation.isValid)
        assertEquals(listOf(MmsFailure.NO_PARTS), validation.failures)
        assertEquals(0L, validation.totalBytes)
    }

    @Test
    fun tooManyPartsIsRefused() {
        val validation = validateMms(
            List(5) { textPart(10) }, headers(), limits)

        assertEquals(listOf(MmsFailure.TOO_MANY_PARTS), validation.failures)
    }

    @Test
    fun oversizedPartIsRefused() {
        val validation = validateMms(listOf(textPart(401)), headers(), limits)

        assertEquals(listOf(MmsFailure.PART_TOO_LARGE), validation.failures)
        assertEquals(401L, validation.totalBytes)
    }

    @Test
    fun messageSumOverCapIsRefusedEvenWhenEveryPartFits() {
        val validation = validateMms(
            listOf(textPart(350), textPart(350), textPart(350)),
            headers(),
            limits,
        )

        assertEquals(listOf(MmsFailure.MESSAGE_TOO_LARGE), validation.failures)
        assertEquals(1_050L, validation.totalBytes)
    }

    @Test
    fun exactlyAtTheCapsIsAccepted() {
        val validation = validateMms(
            List(4) { textPart(250) }, headers(), limits)

        assertTrue(validation.isValid)
        assertEquals(1_000L, validation.totalBytes)
    }

    @Test
    fun noRecipientsIsRefused() {
        val validation = validateMms(
            listOf(textPart()), headers(emptyList()), limits)

        assertEquals(listOf(MmsFailure.NO_RECIPIENTS), validation.failures)
    }

    @Test
    fun failuresAreReportedInDeterministicOrder() {
        val validation = validateMms(
            emptyList(), headers(emptyList()), limits)

        assertEquals(
            listOf(MmsFailure.NO_PARTS, MmsFailure.NO_RECIPIENTS),
            validation.failures,
        )
    }

    @Test
    fun partTextAndSubjectAreNeverPrinted() {
        val part = MmsPart(
            MmsPartType.TEXT, "text/plain", 5, text = "secret body")
        val header = MmsHeaders(
            listOf("recipient-1"), subject = "secret subject")

        assertFalse(part.toString().contains("secret body"))
        assertFalse(header.toString().contains("secret subject"))
    }

    @Test
    fun partNameAndLocationAreNeverPrinted() {
        val part = MmsPart(
            MmsPartType.IMAGE,
            "image/jpeg",
            5,
            name = "secret-photo.jpg",
            location = "content://mms/part/secret-locator",
        )

        val rendered = part.toString()
        assertFalse(rendered.contains("secret-photo.jpg"))
        assertFalse(rendered.contains("secret-locator"))
        assertFalse(rendered.contains("content://"))
        assertTrue(rendered.contains("namePresent=true"))
        assertTrue(rendered.contains("locationPresent=true"))
    }

    @Test
    fun onlyATextPartCanCarryText() {
        assertThrows(IllegalArgumentException::class.java) {
            MmsPart(MmsPartType.IMAGE, "image/jpeg", 1, text = "not a text part")
        }
    }

    @Test
    fun limitsMustBePositive() {
        assertThrows(IllegalArgumentException::class.java) {
            MmsLimits(maxMessageBytes = 0, maxPartBytes = 1, maxParts = 1)
        }
    }

    @Test
    fun recipientIdsMustNotBeBlank() {
        assertThrows(IllegalArgumentException::class.java) {
            MmsHeaders(recipientIds = listOf("recipient-1", " "))
        }
    }
}
