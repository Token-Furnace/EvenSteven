package org.evensteven.voicemail.omtp

import org.evensteven.voicemail.testkit.KnownBug
import org.evensteven.voicemail.testkit.KnownBugRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class CarrierTextMatrixTest {
    @get:Rule val knownBugs = KnownBugRule()

    @Test
    fun aFullStatusTextGivesEveryField() {
        val text = parseCarrierText("//VVM:STATUS:st=R;rc=0;srv=2:vvm.example.net;ipt=143;u=a@b;pw=x")!!
        assertEquals("STATUS", text.event)
        assertEquals(
            mapOf("st" to "R", "rc" to "0", "srv" to "2:vvm.example.net", "ipt" to "143", "u" to "a@b", "pw" to "x"),
            text.fields,
        )
    }

    @Test
    fun aSyncTextIsRecognised() {
        val text = parseCarrierText("//VVM:SYNC:ev=NM;id=12;c=2;t=v;s=5555550100;dt=27/12/2026 10:00 +0000;l=7")!!
        assertEquals("SYNC", text.event)
        assertEquals("NM", text.fields["ev"])
        assertEquals("27/12/2026 10:00 +0000", text.fields["dt"])
    }

    @Test
    fun onlyTheFirstEqualsSignSeparatesKeyAndValue() {
        assertEquals("a=b==", parseCarrierText("//VVM:STATUS:pw=a=b==")!!.fields["pw"])
    }

    @Test
    fun piecesWithoutAKeyAreDropped() {
        assertEquals(
            mapOf("st" to "R"),
            parseCarrierText("//VVM:STATUS:;;junk;=nokey;st=R;")!!.fields,
        )
    }

    @Test
    fun spacesAroundAKeyAreIgnoredButAValueIsKept() {
        assertEquals(" a b ", parseCarrierText("//VVM:STATUS: pw = a b ")!!.fields["pw"])
    }

    @Test
    fun textsThatAreNotVoicemailTextsGiveNull() {
        for (body in listOf(
            "", "hello", "//VVM", "//VVM:", "//VVM:STATUS", "//VVM::st=R", " //VVM:STATUS:st=R",
            "x//VVM:STATUS:st=R", "//vvm:STATUS:st=R", "//VVMSTATUS:st=R", "STATUS:st=R",
        )) {
            assertNull("\"$body\"", parseCarrierText(body))
        }
    }

    @Test
    fun aTextWithNoFieldsStillNamesItsEvent() {
        assertEquals(emptyMap<String, String>(), parseCarrierText("//VVM:SYNC:")!!.fields)
    }

    @Test
    fun valuesNeverReachThePrintedForm() {
        val printed = parseCarrierText("//VVM:STATUS:u=someone;pw=topsecret").toString()
        assertFalse(printed, "topsecret" in printed || "someone" in printed)
    }

    @Test
    fun aVeryLongTextDoesNotBreakTheReader() {
        val body = "//VVM:STATUS:" + (1..5_000).joinToString(";") { "k$it=$it" }
        assertEquals(5_000, parseCarrierText(body)!!.fields.size)
    }

    @Test
    @KnownBug("a line break after the last field stays in its value, so st=R or a password gets a newline")
    fun aTrailingLineBreakIsNotPartOfTheLastValue() {
        assertEquals("R", parseCarrierText("//VVM:STATUS:rc=0;st=R\r\n")!!.fields["st"])
    }

    // Field names and order as seen on a live Telus line on 2026-12-27; values are made up.
    @Test
    fun theFieldsTelusSendsAreAllKept() {
        val status = parseCarrierText(
            "//VVM:STATUS:st=R;rc=0;dn=5550100100;srv=vvm.example.net;u=a@b;ipt=143;pw=x;pw_len=4",
        )!!
        assertEquals(listOf("st", "rc", "dn", "srv", "u", "ipt", "pw", "pw_len"), status.fields.keys.toList())
        val arrived = parseCarrierText("//VVM:SYNC:ev=NM;id=8;c=2;t=v;s=5550100100;dt=27/12/2026 17:47 -0500;l=6")!!
        assertEquals(listOf("ev", "id", "c", "t", "s", "dt", "l"), arrived.fields.keys.toList())
        assertEquals("MBU", parseCarrierText("//VVM:SYNC:ev=MBU;id=8;c=1")!!.fields["ev"])
    }
}
