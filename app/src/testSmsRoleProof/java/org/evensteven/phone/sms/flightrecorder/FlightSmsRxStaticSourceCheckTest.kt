package org.evensteven.phone.sms.flightrecorder

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PART C slice 1 (spec B.5): no silent hole can grow back - every
 * `return IntakeOutcome.Refused` and every `catch` in the three receive-path
 * classes is preceded by (or contains) a recorder call. Parses the .kt sources.
 */
class FlightSmsRxStaticSourceCheckTest {

    private fun findSource(relative: String): File {
        var dir = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.exists()) return candidate
            dir = dir.parentFile
        }
        return File(relative)
    }

    private val files = listOf(
        findSource("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsCompleteMessageIntake.kt"),
        findSource("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/DurableSmsDelivery.kt"),
    )

    @Test
    fun everyRefusedReturnIsPrecededByARecorderCall() {
        val problems = mutableListOf<String>()
        for (file in files) {
            val lines = file.readLines()
            for (i in lines.indices) {
                if (!lines[i].contains("return IntakeOutcome.Refused")) continue
                if (!precededByRecorder(lines, i)) {
                    problems.add("${file.name}:${i + 1}: ${lines[i].trim()}")
                }
            }
        }
        assertTrue("unrecorded Refused returns: $problems", problems.isEmpty())
    }

    @Test
    fun everyCatchHasARecorderCall() {
        val problems = mutableListOf<String>()
        for (file in files) {
            val lines = file.readLines()
            for (i in lines.indices) {
                if (!lines[i].trim().startsWith("catch")) continue
                val block = catchBlock(lines, i)
                if (block.none { isRecorderCall(it) }) {
                    problems.add("${file.name}:${i + 1}: catch without recorder call")
                }
            }
        }
        assertTrue("unrecorded catches: $problems", problems.isEmpty())
    }

    private fun precededByRecorder(lines: List<String>, returnIndex: Int): Boolean {
        var i = returnIndex - 1
        while (i >= 0) {
            val t = lines[i].trim()
            if (t.contains("FlightSmsRxRecorder.emit") || t.contains("FlightRecorderHooks.record") ||
                t.contains("FlightSmsRxRecorder.noteDeliver")
            ) return true
            val skeleton = t.replace(",", "").trim()
            val argOrBrace = skeleton.isEmpty() || skeleton.all { it == ')' || it == '}' || it == ']' || it == '{' } ||
                t.startsWith("f =") || t.startsWith("SmsRxCode.") || t.startsWith("mapOf(") ||
                t.startsWith("\"") || t.startsWith("org.evensteven") || t.startsWith("id =") ||
                t.startsWith("sub =") || t.startsWith("slot =") || t.endsWith(",")
            if (!argOrBrace) return false
            i--
        }
        return false
    }

    private fun isRecorderCall(line: String): Boolean =
        line.contains("FlightSmsRxRecorder.emit") || line.contains("FlightRecorderHooks.record") ||
            line.contains("FlightSmsRxRecorder.noteDeliver")

    private fun catchBlock(lines: List<String>, catchIndex: Int): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var started = false
        for (i in catchIndex until lines.size) {
            val line = lines[i]
            out.add(line)
            depth += line.count { it == '{' } - line.count { it == '}' }
            if (line.contains("{")) started = true
            if (started && depth <= 0 && i > catchIndex) break
        }
        return out
    }
}
