package org.evensteven.phone.sms.flightrecorder

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PART C slice 1 (spec B.5): no silent hole can grow back - every early return
 * (`IntakeOutcome.Refused`, `AdapterOutcome.Refused`, `clearPending()`, RoleLost/Duplicate/Pending,
 * `DurableDeliveryResult(...)`, `roleLost(...)`, and the receiver's bare `return` / `return //`
 * forms) and every `catch` - including the `} catch (...) {` form - in the receive-path classes
 * is preceded by (or contains) a recorder call. Parses the .kt sources.
 *
 * The classes: SmsCompleteMessageIntake.kt (intake + the SmsDeliveryEligibilityReceiver receiver),
 * DurableSmsDelivery.kt, AndroidInboundSmsAdapter.kt (spec B.5 "the three classes" plus the receiver
 * class that lives in the intake file).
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
        findSource("app/src/smsRoleProof/java/org/evensteven/phone/sms/AndroidInboundSmsAdapter.kt"),
    )

    /** Every early-return form the receive path can take without a record. */
    private val earlyReturnMarkers = listOf(
        "IntakeOutcome.Refused",
        "AdapterOutcome.Refused",
        "DecodeResult.Refused",
        "clearPending()",
        "IntakeOutcome.RoleLost",
        "IntakeOutcome.Duplicate",
        "IntakeOutcome.Pending",
        "DurableDeliveryResult(",
        "roleLost(",
    )

    @Test
    fun everyEarlyReturnIsPrecededByARecorderCall() {
        val problems = mutableListOf<String>()
        for (file in files) {
            val lines = file.readLines()
            for (i in lines.indices) {
                val line = lines[i]
                if (!line.contains("return")) continue
                if (earlyReturnMarkers.none { line.contains(it) } && !isBareEarlyReturn(line)) continue
                if (!precededByRecorder(lines, i)) {
                    problems.add("${file.name}:${i + 1}: ${line.trim()}")
                }
            }
        }
        assertTrue("unrecorded early returns: $problems", problems.isEmpty())
    }

    @Test
    fun everyCatchHasARecorderCall() {
        val problems = mutableListOf<String>()
        for (file in files) {
            val lines = file.readLines()
            for (i in lines.indices) {
                if (!isCatchLine(lines[i])) continue
                val block = catchBlock(lines, i)
                if (block.none { isRecorderCall(it) }) {
                    problems.add("${file.name}:${i + 1}: catch without recorder call")
                }
            }
        }
        assertTrue("unrecorded catches: $problems", problems.isEmpty())
    }

    /** alertStorageFailure( counts as a record only because it always emits one (PR #1098). */
    @Test
    fun alertStorageFailureAlwaysEmits() {
        val lines = files.first { it.name == "DurableSmsDelivery.kt" }.readLines()
        val start = lines.indexOfFirst { it.contains("private fun alertStorageFailure(") }
        assertTrue("alertStorageFailure exists", start >= 0)
        val body = lines.drop(start + 1).takeWhile { it != "    }" }
        val emits = body.count { it.contains("FlightSmsRxRecorder.emit(") }
        assertTrue("alertStorageFailure emits on both outcomes: $body", emits >= 2)
        assertTrue("posted branch records", body.any { it.contains("SmsRxCode.ALERT_POSTED") })
        assertTrue("suppressed branch records", body.any { it.contains("SmsRxCode.ALERT_SUPPRESSED") })
    }

    /** deliveryFailed( counts as a record above only because it always emits one. */
    @Test
    fun deliveryFailedAlwaysEmits() {
        val lines = files.first { it.name == "DurableSmsDelivery.kt" }.readLines()
        val start = lines.indexOfFirst { it.contains("private fun deliveryFailed(") }
        assertTrue("deliveryFailed exists", start >= 0)
        val body = lines.drop(start + 1).takeWhile { it != "    }" }
        val emit = body.indexOfFirst { it.startsWith("        FlightSmsRxRecorder.emit(") }
        assertTrue("deliveryFailed emits unconditionally: $body", emit >= 0)
        assertTrue("EXIT_EXCEPTION is the record", body[emit + 1].contains("SmsRxCode.EXIT_EXCEPTION"))
        assertTrue("nothing returns before the record", body.take(emit).none { it.contains("return") })
    }

    private fun isCatchLine(line: String): Boolean =
        Regex("^[}\\s]*catch\\b").containsMatchIn(line.trim())

    /** The receiver class's bare early returns: `return`, `return;`, `return // reason`. */
    private fun isBareEarlyReturn(line: String): Boolean =
        Regex("^return(\\s*//.*)?;?$").containsMatchIn(line.trim())

    private fun precededByRecorder(lines: List<String>, returnIndex: Int): Boolean {
        var i = returnIndex - 1
        while (i >= 0) {
            val t = lines[i].trim()
            if (recordProducing(t)) return true
            val skeleton = t.replace(",", "").trim()
            val control = t.startsWith("if (") || t.startsWith("if!") || t.startsWith("else") ||
                t.startsWith("when") || t.startsWith("->") || t.startsWith("try") || t.startsWith("} catch")
            val argOrBrace = control || skeleton.isEmpty() || skeleton.all { it == ')' || it == '}' || it == ']' || it == '{' } ||
                t.startsWith("f =") || t.startsWith("SmsRxCode.") || t.startsWith("MmsRxCode.") ||
                t.startsWith("mapOf(") ||
                t.startsWith("\"") || t.startsWith("org.evensteven") || t.startsWith("id =") ||
                t.startsWith("sub =") || t.startsWith("slot =") || t.endsWith(",") ||
                // finishPending() emits the FINISHED record for the delivery it closes
                t.startsWith("finishPending(")
            if (!argOrBrace) return false
            i--
        }
        return false
    }

    /**
     * Only record-producing calls count (spec B.5 second test): an emit (or the
     * emitRoleGateExit wrapper, which emits the terminal itself), a direct
     * FlightRecorderHooks.record, finishPending (writes the closing FINISHED)
     * noteDeliver (the DELIVER_INTENT arrival note) and deliveryFailed (emits
     * EXIT_EXCEPTION, pinned by deliveryFailedAlwaysEmits). A bare recorder touch
     * that produces no record - bindRxId/clearRxId, totalMsSinceDeliver() and
     * friends - must NOT satisfy the check, so a silent early return cannot
     * hide behind it.
     */
    private fun recordProducing(line: String): Boolean =
        line.contains("FlightSmsRxRecorder.emit") ||
            line.contains("FlightRecorderHooks.record(") ||
            line.contains("finishPending(") ||
            line.contains("noteDeliver(") ||
            line.contains("alertStorageFailure(") ||
            line.contains("deliveryFailed(")

    private fun isRecorderCall(line: String): Boolean = recordProducing(line)

    private fun catchBlock(lines: List<String>, catchIndex: Int): List<String> {
        val out = mutableListOf<String>()
        var depth = if (lines[catchIndex].contains("{")) 1 else 0
        var started = lines[catchIndex].contains("{")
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
