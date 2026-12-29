package org.evensteven.phone.ui.contacts

import org.evensteven.phone.R
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallFailureDisplay
import org.evensteven.phone.model.CallFailureFields
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * #833 tests-only slice J4b: pins the ContactCardSheet details "raw cause
 * chain" section presentation (ContactCardSheet.kt #833 block) as a pure
 * JVM mapping, derived read-only from [CallFailureDisplay] and the record's
 * landed failure fields -- no source edits.
 *
 * Mirrors the section verbatim: main reason line exactly as reported + small
 * code line under it (layout pair), then the labelled raw chain rows for every
 * received field, blank fields omitted, never-empty fallback to the reported
 * code line ("code N") when nothing is known while raw fields stay rendered.
 *
 * Wording strings (cellular "code N" family, fallback wording) are interim
 * PENDING-SHRI-RULING; the plumbing and layout pinned here are exact.
 */
class ContactCardSheetCauseSectionTest {

    // ------------------------------------------------------------------ fixtures

    private fun failedRecord(
        fields: CallFailureFields?,
        transport: CallTransportType = CallTransportType.CELLULAR,
        direction: CallDirection = CallDirection.FAILED,
        remoteNumber: String = "+1 202-555-0101",
        failureVerbatim: String? = null,
        failureReasonMain: String? = null,
        failureCodeLine: String? = null
    ): UnifiedCallRecord = UnifiedCallRecord(
        uniqueKey = "failed-1",
        transportType = transport,
        lineId = null,
        lineLabel = "SIM 1",
        remoteNumber = remoteNumber,
        remoteName = "Remote",
        direction = direction,
        timestampMs = 1_700_000_000_000L,
        durationSec = 0L,
        failureFields = fields,
        failureVerbatim = failureVerbatim,
        failureReasonMain = failureReasonMain,
        failureCodeLine = failureCodeLine
    )

    private fun contact(sourceCall: UnifiedCallRecord? = null): DeviceContact =
        DeviceContact(
            id = "contact-1",
            name = "Alice",
            number = "+1 202-555-0101",
            contactId = null,
            sourceCall = sourceCall
        )

    // ------------------------------------------- pure derivation of the section
    //
    // Read-only mirror of ContactCardSheet.kt's #833 block: trigger, main
    // reason line + small code line layout order, then the labelled raw chain
    // rows in their fixed order with blank-skipping and quoted reason text.

    private fun sectionVisible(contact: DeviceContact): Boolean =
        contact.sourceCall?.failureFields != null

    private val words = CallFailureDisplay.Words("Call not connected", "Call declined", "Number not found", "The line is busy")

    private fun sectionMainReason(fields: CallFailureFields?, transport: CallTransportType): String =
        // Shri correction 13:32Z + vague list (Steve OK 13:59Z) mirror of
        // production: vague failures (no reason text, 403, 404-on-SIM) show
        // the "Call not connected" main line; clear reasons exactly as
        // reported; never code-as-main.
        CallFailureDisplay.lines(fields, transport, words).main

    private fun sectionCodeLine(fields: CallFailureFields?, transport: CallTransportType): String? =
        // Production renders the small line under the main line whenever there
        // is one to report: reported text + code on the vague list with text,
        // codes only without, clear failures keep the code line.
        CallFailureDisplay.lines(fields, transport, words).small

    /** Ordered section render: [main reason line, small code line?, raw rows...]. */
    private fun sectionRenderOrder(contact: DeviceContact): List<String> {
        val failed = contact.sourceCall ?: return emptyList()
        val fields = failed.failureFields ?: return emptyList()
        val transport = failed.transportType
        val main = sectionMainReason(fields, transport)
        val code = sectionCodeLine(fields, transport)
        val rows = sectionRows(fields)
        return listOf(main) + (code?.let { listOf(it) } ?: emptyList()) + rows
    }

    private fun englishStrings(): Map<String, String> {
        val candidates = listOf(File("src/main/res"), File("app/src/main/res"))
        val resDir = candidates.firstOrNull { it.isDirectory } ?: candidates.first()
        val file = File(resDir, "values/strings.xml")
        assertTrue("missing $file", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>(nodes.length)
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i)
            map[elem.attributes.getNamedItem("name").nodeValue] = elem.textContent
        }
        return map
    }

    private fun labelRow(labelKey: String, value: String?): String? {
        val v = value ?: return null
        if (v.isBlank()) return null
        val labels = englishStrings()
        val label = labels[labelKey] ?: labelKey
        val format = labels["label_value_format"] ?: "%1\$s: %2\$s"
        return String.format(format, label, v)
    }

    private fun sectionRows(fields: CallFailureFields?): List<String> =
        listOfNotNull(
            labelRow("cause_label_telecom_code", fields?.telecomCode?.toString()),
            labelRow("cause_label_telecom_label", fields?.telecomLabel),
            labelRow("cause_label_telecom_description", fields?.telecomDescription),
            labelRow("cause_label_telecom_reason", fields?.telecomReason),
            labelRow("cause_label_telephony_cause", fields?.telephonyCause?.toString()),
            labelRow("cause_label_precise_cause", fields?.preciseCause?.toString()),
            labelRow("cause_label_ims_code", fields?.imsCode?.toString()),
            labelRow("cause_label_ims_extra", fields?.imsExtra?.toString()),
            labelRow("cause_label_ims_extra_text", fields?.imsExtraText),
            labelRow("cause_label_sip_status", fields?.sipStatus?.toString()),
            labelRow("cause_label_sip_phrase", fields?.sipPhrase),
            labelRow("cause_label_reason_protocol", fields?.sipReasonProtocol),
            labelRow("cause_label_reason_cause", fields?.sipReasonCause?.toString()),
            fields?.sipReasonText?.let { text -> labelRow("cause_label_reason_text", "\"$text\"") }
        )

    // ------------------------------------------------------------------- tests

    @Test
    fun sectionHidden_whenSourceCallNull_orFailureFieldsNull() {
        assertFalse(sectionVisible(contact(null)))
        assertTrue(sectionRenderOrder(contact(null)).isEmpty())

        val noFailure = failedRecord(fields = null)
        val contactNoFailure = contact(noFailure)
        assertFalse(sectionVisible(contactNoFailure))
        assertTrue(sectionRenderOrder(contactNoFailure).isEmpty())
    }

    @Test
    fun sipChain_mainReasonExactlyAsReported_thenSmallCodeLineUnderIt() {
        val fields = CallFailureFields(
            sipStatus = 503,
            sipPhrase = "Service Unavailable",
            sipReasonProtocol = "Q.850",
            sipReasonCause = 34,
            sipReasonText = "No Circuit Available"
        )
        val rec = failedRecord(fields = fields, transport = CallTransportType.SIP)
        val c = contact(rec)

        assertTrue(sectionVisible(c))
        // Main reason line: reason text exactly as reported (the SIP reason phrase).
        assertEquals("Service Unavailable", sectionMainReason(fields, CallTransportType.SIP))
        // Small code line under it: SIP status plus Q.850 cause when the Reason header carried one.
        assertEquals("SIP 503 · Q.850 34", sectionCodeLine(fields, CallTransportType.SIP))
        // Layout: main reason line, then the small code line, then the raw rows.
        val order = sectionRenderOrder(c)
        assertEquals("Service Unavailable", order[0])
        assertEquals("SIP 503 · Q.850 34", order[1])
        assertTrue(order.indexOf("Reason text: \"No Circuit Available\"") > 1)
    }

    @Test
    fun sipBareCodeNoReasonText_mainIsCallNotConnected_smallCodeLineUnderIt() {
        val fields = CallFailureFields(sipStatus = 486)
        val rec = failedRecord(fields = fields, transport = CallTransportType.SIP)
        val c = contact(rec)
        // No reason text (Shri correction 13:32Z): the vague/unknown main line
        // "Call not connected" with the code line underneath it - never
        // code-as-main, never a second repeat of the code.
        assertEquals("Call not connected", sectionMainReason(fields, CallTransportType.SIP))
        assertEquals("SIP 486", sectionCodeLine(fields, CallTransportType.SIP))
        val order = sectionRenderOrder(c)
        assertEquals("Call not connected", order[0])
        assertEquals("SIP 486", order[1])
        assertFalse(order.drop(2).contains("SIP 486"))
    }

    @Test
    fun cellularChain_mainOsLabelExactlyAsReported_smallCodeNFamilyUnderIt() {
        val fields = CallFailureFields(
            telecomCode = 5,
            telecomLabel = "Number unobtainable",
            telecomDescription = "user busy",
            telecomReason = "unassigned number"
        )
        val rec = failedRecord(fields = fields, transport = CallTransportType.CELLULAR)
        val c = contact(rec)

        // Main line: OS label exactly as reported (label wins over description/reason).
        assertEquals("Number unobtainable", sectionMainReason(fields, CallTransportType.CELLULAR))
        val code = sectionCodeLine(fields, CallTransportType.CELLULAR)
        assertNotNull(code)
        assertTrue("interim code N family: $code", code!!.startsWith("code "))
        assertTrue(code.contains("5"))
        val order = sectionRenderOrder(c)
        assertEquals("Number unobtainable", order[0])
        assertEquals(code, order[1])
    }

    @Test
    fun cellularFallback_whenOnlyCodeKnown_mainCallNotConnected_codeUnderneath_andRawKeepsRawFields() {
        val fields = CallFailureFields(telecomCode = 7)
        val rec = failedRecord(fields = fields, transport = CallTransportType.CELLULAR)
        val c = contact(rec)

        val main = sectionMainReason(fields, CallTransportType.CELLULAR)
        assertFalse(main.isBlank())
        // Shri correction 13:32Z: no reason text -> "Call not connected" main
        // line with the reported constant underneath, shown exactly once.
        assertEquals("Call not connected", main)
        assertEquals("code 7", sectionCodeLine(fields, CallTransportType.CELLULAR))
        val order = sectionRenderOrder(c)
        assertEquals(main, order[0])
        assertEquals("code 7", order[1])
        assertFalse(order.drop(2).contains("code 7"))
        // Raw fields stay rendered even when the main line is the fallback.
        assertTrue(sectionRows(fields).contains("Telecom code: 7"))
    }

    @Test
    fun unknownDefaults_neverEmptyFallbackAndRawKeepsRawFields() {
        val fields = CallFailureFields()
        val rec = failedRecord(fields = fields, transport = CallTransportType.CELLULAR)
        val c = contact(rec)

        val main = sectionMainReason(fields, CallTransportType.CELLULAR)
        assertFalse(main.isBlank())
        assertEquals("Call not connected", main)
        assertEquals("code 0", sectionCodeLine(fields, CallTransportType.CELLULAR))
        // Raw fields kept: Telecom code 0 = UNKNOWN still rendered as received.
        assertTrue(sectionRows(fields).contains("Telecom code: 0"))

        // SIP transport with nothing known: same vague/unknown main line with
        // the reported constant underneath, no invented SIP code line.
        val sipRec = failedRecord(fields = fields, transport = CallTransportType.SIP)
        val sipC = contact(sipRec)
        assertEquals("Call not connected", sectionMainReason(fields, CallTransportType.SIP))
        assertEquals("code 0", sectionCodeLine(fields, CallTransportType.SIP))
        val sipOrder = sectionRenderOrder(sipC)
        assertEquals("Call not connected", sipOrder[0])
        assertEquals("code 0", sipOrder[1])
        assertTrue(sipOrder.drop(2).none { it.startsWith("SIP ") })
        assertTrue(sipOrder.contains("Telecom code: 0"))
    }

    @Test
    fun allRawChainFields_renderedLabelledPairsInFixedOrder() {
        val fields = CallFailureFields(
            telecomCode = 1,
            telecomLabel = "L",
            telecomDescription = "D",
            telecomReason = "R",
            telephonyCause = 2,
            preciseCause = 3,
            imsCode = 4,
            imsExtra = 5,
            imsExtraText = "ims msg",
            sipStatus = 486,
            sipPhrase = "Busy Here",
            sipReasonProtocol = "Q.850",
            sipReasonCause = 34,
            sipReasonText = "No Circuit"
        )
        val rows = sectionRows(fields)
        assertEquals(
            listOf(
                "Telecom code: 1",
                "Telecom label: L",
                "Telecom description: D",
                "Telecom reason: R",
                "Telephony cause: 2",
                "Precise cause: 3",
                "IMS code: 4",
                "IMS extra: 5",
                "IMS extra text: ims msg",
                "SIP status: 486",
                "SIP phrase: Busy Here",
                "Reason protocol: Q.850",
                "Reason cause: 34",
                "Reason text: \"No Circuit\""
            ),
            rows
        )
    }

    @Test
    fun blankAndNullFields_omitted_onlyReceivedFieldsRender() {
        val fields = CallFailureFields(
            telecomCode = 7,
            telecomLabel = "",
            telecomDescription = "   ",
            telecomReason = null,
            sipPhrase = "",
            imsExtraText = "  "
        )
        assertEquals(listOf("Telecom code: 7"), sectionRows(fields))

        val emptyish = CallFailureFields(telecomLabel = " ", telecomDescription = "")
        assertEquals(listOf("Telecom code: 0"), sectionRows(emptyish))
    }

    @Test
    fun reasonText_quotedWhereReceived() {
        val withText = CallFailureFields(sipReasonText = "No Circuit Available")
        assertTrue(sectionRows(withText).contains("Reason text: \"No Circuit Available\""))
        val without = CallFailureFields(sipReasonText = null)
        assertFalse(sectionRows(without).any { it.startsWith("Reason text") })
    }

    @Test
    fun sectionTitle_andLabels_presentAndDistinct() {
        val strings = englishStrings()
        assertTrue(strings.getValue("cause_section_title").isNotBlank())
        for (key in listOf(
                "cause_label_telecom_code",
                "cause_label_telecom_label",
                "cause_label_telecom_description",
                "cause_label_telecom_reason",
                "cause_label_telephony_cause",
                "cause_label_precise_cause",
                "cause_label_ims_code",
                "cause_label_ims_extra",
                "cause_label_ims_extra_text",
                "cause_label_sip_status",
                "cause_label_sip_phrase",
                "cause_label_reason_protocol",
                "cause_label_reason_cause",
                "cause_label_reason_text",
                "label_value_format"
        )) {
            assertTrue("blank $key", strings[key].isNullOrBlank().not())
        }
        assertNotEquals(
            strings["cause_label_telecom_code"],
            strings["cause_label_telephony_cause"]
        )
    }

    @Test
    fun failedDirectionTalkBackLabel_isLocalizedHistoryFailedResource() {
        assertNotEquals(0, R.string.history_failed)
        assertNotEquals(R.string.history_failed, R.string.history_missed)
        assertNotEquals(R.string.history_failed, R.string.history_outgoing)
        assertNotEquals(R.string.history_failed, R.string.phase_incoming)
        assertEquals(CallDirection.FAILED, CallDirection.valueOf("FAILED"))
        val strings = englishStrings()
        assertTrue(strings.getValue("history_failed").isNotBlank())
    }

    @Test
    fun presentation_from_readOnly_toleratesFailedSourceCallRecord() {
        val fields = CallFailureFields(
            telecomCode = 5,
            telecomLabel = "Number unobtainable",
            sipStatus = 503,
            sipPhrase = "Service Unavailable"
        )
        val rec = failedRecord(fields = fields, transport = CallTransportType.CELLULAR)
        val c = contact(rec)
        val state = ContactCardPresentation.from(
            c,
            AvailableLinesSnapshot(emptyList(), emptyList()),
            emptyList()
        )
        assertEquals("Alice", state.displayName)
        assertEquals("+1 202-555-0101", state.displayNumber)
        assertTrue(state.history.isEmpty())
        assertTrue(state.lineOptions.isEmpty())
        assertFalse(state.showLineSection)
    }

    @Test
    fun recordFailureCarry_fieldsVerbatimReasonMainReasonCodeLanded() {
        val rec = failedRecord(
            fields = CallFailureFields(sipStatus = 503, sipPhrase = "Service Unavailable"),
            transport = CallTransportType.SIP,
            failureVerbatim = "503 Service Unavailable",
            failureReasonMain = "Service Unavailable",
            failureCodeLine = "SIP 503"
        )
        assertEquals("503 Service Unavailable", rec.failureVerbatim)
        assertEquals("Service Unavailable", rec.failureReasonMain)
        assertEquals("SIP 503", rec.failureCodeLine)
        assertNotNull(rec.failureFields)
        assertEquals(CallDirection.FAILED, rec.direction)
    }
}
