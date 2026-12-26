package org.evensteven.phone.report

import java.io.File
import org.evensteven.phone.data.UnexpectedExitMapping
import org.evensteven.phone.data.UnexpectedExitRecord

/** The newest recorded crash, freeze or kill, for the report screen. */
object LastFailure {

    private const val KEEP_MS = 7L * 24 * 60 * 60 * 1000

    /** Deletes records older than a week, then returns the newest one left. */
    fun read(dir: File, nowMs: Long = System.currentTimeMillis()): CrashRecord? {
        val jvm = CrashCapture.readLastRecord(dir)
        val exit = ProcessExitReader.readLastExit(dir)?.let(::asCrashRecord)
        if (jvm != null && !jvm.isFresh(nowMs)) CrashCapture.deleteRecord(dir)
        if (exit != null && !exit.isFresh(nowMs)) ProcessExitReader.deleteRecord(dir)
        return newestOf(jvm?.takeIf { it.isFresh(nowMs) }, exit?.takeIf { it.isFresh(nowMs) })
    }

    private fun CrashRecord.isFresh(nowMs: Long) = nowMs - timestampMs <= KEEP_MS

    /** Deletes the records but keeps the "seen up to here" mark and the loop counters. */
    fun discard(dir: File) {
        CrashCapture.deleteRecord(dir)
        ProcessExitReader.deleteRecord(dir)
    }

    /** The same death seen twice resolves to the JVM record, which knows the exception. */
    internal fun newestOf(jvm: CrashRecord?, exit: CrashRecord?): CrashRecord? = when {
        jvm == null -> exit
        exit == null -> jvm
        UnexpectedExitMapping.isSameDeath(jvm.timestampMs, exit.timestampMs) -> jvm
        exit.timestampMs >= jvm.timestampMs -> exit
        else -> jvm
    }

    private fun asCrashRecord(exit: UnexpectedExitRecord) = CrashRecord(
        buildVersion = exit.buildVersion,
        buildCode = exit.buildCode,
        apiLevel = exit.apiLevel,
        errorClassSimpleName = exit.category.name +
            if (exit.status != 0) " (signal ${exit.status})" else "",
        errorClassPackage = "process-exit",
        frames = exit.frames,
        timestampMs = exit.timestampMs,
        crashLoopCounter = 0,
    )
}
