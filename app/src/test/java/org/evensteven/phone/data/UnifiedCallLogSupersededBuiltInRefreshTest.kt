package org.evensteven.phone.data

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Source-order regression for #1475: stale built-in lookups must not hold up a newer refresh. */
class UnifiedCallLogSupersededBuiltInRefreshTest {
    private val source = listOf(
        File("src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"),
        File("app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"),
    ).first { it.exists() }.readText()

    private val refreshBody = source.substringAfter("fun refreshAll() {")
        .substringBefore("\n    // A favorite edit")

    @Test
    fun supersededRefreshAbandonsBuiltInLoopBeforePublication() {
        val batchStart = refreshBody.indexOf("if (gen != refreshGeneration.get()) return@withLock")
        val resolve = refreshBody.indexOf("for (entry in ctx.resolveAll(seq)) {")
        val loopGuard = refreshBody.indexOf("if (gen != refreshGeneration.get()) return@withLock", resolve)
        val loopEnd = refreshBody.indexOf("\n                }", resolve)
        val publication = refreshBody.indexOf("withContext(Dispatchers.Main.immediate)", resolve)

        assertTrue("batch-start generation check must precede built-in resolution", batchStart >= 0 && batchStart < resolve)
        assertTrue("built-in resolve loop must exist", resolve >= 0)
        assertTrue("generation check must be inside the per-entry loop", loopGuard > resolve && loopGuard < loopEnd)
        assertTrue("stale loop must abandon before the Main publication gate", loopGuard < publication)
    }
}
