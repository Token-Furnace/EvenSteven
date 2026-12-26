package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1280 source pins for SavedCallAudioRemoval: the removal asks nothing about
 * battery, heat or a running call, keeps its steps independent and in order,
 * and never creates or replaces the old key. Sites with no host-JVM harness
 * are pinned at the source seam the lead can re-check by reading.
 */
class SavedCallAudioRemovalSourceTest {

    private fun firstExisting(vararg paths: String): File = paths.map(::File).first { it.exists() }

    private fun readSource(vararg paths: String): String = firstExisting(*paths).readText()

    @Test
    fun theRemovalAsksNothingAboutBatteryHeatOrACall() {
        val source = readSource(
            "src/main/java/org/evensteven/phone/service/SavedCallAudioRemoval.kt",
            "app/src/main/java/org/evensteven/phone/service/SavedCallAudioRemoval.kt",
        )
        listOf("BatteryManager", "THERMAL_STATUS", ".hot()", "hasActiveCall", "inAnyCall", "isWritingUp").forEach {
            assertFalse("the removal must not ask about $it", source.contains(it))
        }
    }

    @Test
    fun theStepsRunInOrderAndEachOneIsIndependent() {
        val source = readSource(
            "src/main/java/org/evensteven/phone/service/SavedCallAudioRemoval.kt",
            "app/src/main/java/org/evensteven/phone/service/SavedCallAudioRemoval.kt",
        )
        val cancel = source.indexOf("jobs.cancel(OLD_JOB_ID)")
        val folder = source.indexOf("deleteRecursively()")
        val giveUp = source.indexOf("giveUp(entry.callId)")
        val key = source.indexOf("deleteEntry(OLD_KEY_ALIAS)")
        assertTrue("cancel the old job first", cancel in 0..folder)
        assertTrue("delete the saved audio before the queue", folder < giveUp)
        assertTrue("give up the waiting calls before the key", giveUp < key)
        assertTrue("each step is its own runCatching island", source.split("runCatching").size - 1 >= 4)
    }

    @Test
    fun theOldKeyIsNeverCreatedOrReplaced() {
        val source = readSource(
            "src/main/java/org/evensteven/phone/service/SavedCallAudioRemoval.kt",
            "app/src/main/java/org/evensteven/phone/service/SavedCallAudioRemoval.kt",
        )
        listOf("KeyGenerator", "createFreshKey", "EncryptedStoreKeyManager", "getOrCreateKey", "generateKey").forEach {
            assertFalse("the removal must never create or replace the old key via $it", source.contains(it))
        }
        assertTrue(source.contains("deleteEntry(OLD_KEY_ALIAS)"))
    }

    @Test
    fun noSavedAudioCodeIsLeftInTheApp() {
        val root = listOf(
            File("src/main/java"),
            File("../app/src/main/java"),
            File("app/src/main/java"),
        ).first { it.exists() }
        val hits = mutableListOf<String>()
        root.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.forEach { file ->
            val text = file.readText()
            listOf("NearAudioLeg", "NearAudioFiles", "NearWriteUpRunner", "NearWriteUpJobService", "MoonshineWriteUp", "NearSaver").forEach { token ->
                if (text.contains(token)) hits.add("${file.path}:$token")
            }
        }
        assertTrue("no saved-audio code left: $hits", hits.isEmpty())
    }

    @Test
    fun nothingRecordsTheOwnSideAnyMore() {
        val pipeline = readSource(
            "src/main/java/org/evensteven/phone/service/CaptionPipeline.kt",
            "app/src/main/java/org/evensteven/phone/service/CaptionPipeline.kt",
        )
        listOf("NearSaver", "NearAudioLeg", "SAVE_FOR_LATER", "saveFromMs").forEach {
            assertFalse("CaptionPipeline must not save audio any more ($it)", pipeline.contains(it))
        }
        val choices = readSource(
            "core-model/src/main/kotlin/org/evensteven/phone/model/SlowPhoneCaptions.kt",
            "../core-model/src/main/kotlin/org/evensteven/phone/model/SlowPhoneCaptions.kt",
            "../../core-model/src/main/kotlin/org/evensteven/phone/model/SlowPhoneCaptions.kt",
        )
        assertFalse("the my-side-later choice is gone", choices.contains("MY_SIDE_LATER"))
        assertFalse("saving for later is gone", choices.contains("SAVE_FOR_LATER"))
    }
}
