package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Audit gaps: the 200k entry cap in both parsers, CSV and JSON shapes. Synthetic numbers only. */
class SpamListAuditCapsTest {

    private fun co(i: Int) = "+57300%07d".format(i)

    private fun lines(n: Int) = (0 until n).joinToString("\n") { co(it) } + "\n"

    private fun csv(n: Int) = "number\n" + (0 until n).joinToString("\n") { co(it) } + "\n"

    private fun json(n: Int) = "[" + (0 until n).joinToString(",") { "\"${co(it)}\"" } + "]"

    @Test fun plainLinesOverTheCapFailTooManyAndAtTheCapPass() {
        assertEquals(SpamListProblem.TOO_MANY, (SpamListParser.parse(lines(200_001), "57") as SpamListParse.Failed).problem)
        val ok = SpamListParser.parse(lines(200_000), "57") as SpamListParse.Ok
        assertEquals(200_000, ok.list.size)
    }

    @Test fun csvOverTheCapFailsTooMany() {
        assertEquals(SpamListProblem.TOO_MANY, (SpamListParser.parse(csv(200_001), "57") as SpamListParse.Failed).problem)
        assertEquals(200_000, (SpamListParser.parse(csv(200_000), "57") as SpamListParse.Ok).list.size)
    }

    @Test fun jsonArrayOverTheCapFailsTooMany() {
        assertEquals(SpamListProblem.TOO_MANY, (SpamListParser.parse(json(200_001), "57") as SpamListParse.Failed).problem)
        assertEquals(200_000, (SpamListParser.parse(json(200_000), "57") as SpamListParse.Ok).list.size)
    }

    @Test fun strictValidationOverTheCapFailsTooManyAndAtTheCapAccepts() {
        val failed = SpamListParser.parseValidated(lines(200_001), setOf("CO"), null) as SpamListValidation.Failed
        assertEquals(SpamListProblem.TOO_MANY, failed.problem)
        val accepted = SpamListParser.parseValidated(lines(200_000), setOf("CO"), null) as SpamListValidation.Accepted
        assertEquals(200_000, accepted.validCount)
        assertEquals(0, accepted.rejectedCount)
        assertTrue(accepted.valid.contains(co(199_999).drop(1)))
    }

    @Test fun strictValidationJsonOverTheCapFailsTooMany() {
        val failed = SpamListParser.parseValidated(json(200_001), setOf("CO"), null) as SpamListValidation.Failed
        assertEquals(SpamListProblem.TOO_MANY, failed.problem)
    }
}
