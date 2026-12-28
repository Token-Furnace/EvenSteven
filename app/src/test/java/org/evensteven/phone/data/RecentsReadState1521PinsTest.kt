package org.evensteven.phone.data

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1521 source-order pins: the Recents read state must keep telling "still
 * reading" from "no calls", so the empty wording never stands for a read that
 * has not finished or failed. Mirrors RecentsCapTruncation1296Test's pins.
 */
class RecentsReadState1521PinsTest {

    private val repository: String = listOf(
        File("src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"),
        File("app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"),
    ).first { it.exists() }.readText()

    private val tab: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/RecentsTab.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/RecentsTab.kt"),
    ).first { it.exists() }.readText()

    private val main: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun repositoryStartsLoadingAndExposesTheStateFlow() {
        assertTrue(repository.contains("MutableStateFlow(RecentsReadState.LOADING)"))
        assertTrue(repository.contains("val callLogsReadState: StateFlow<RecentsReadState> = _callLogsReadState.asStateFlow()"))
    }

    @Test
    fun storeNotReadyPublishesFailedInsteadOfHangingOnLoading() {
        val early = repository.substringAfter("Quarantined/unavailable store: reads are empty, nothing to refresh.")
        assertTrue(early.contains("if (!store.isReady) {"))
        assertTrue(early.contains("_callLogsReadState.value = RecentsReadState.FAILED"))
        assertTrue(early.contains("return@launch"))
    }

    @Test
    fun publicationPinsLoadedOrFailedInsideTheMainGate() {
        val publication = repository.substringAfter("withContext(Dispatchers.Main.immediate)")
        assertTrue(publication.contains("_callLogs.value = HistoryPublication.visible("))
        assertTrue(publication.contains("_callLogsReadState.value ="))
        assertTrue(publication.contains("if (sipLogs == null) RecentsReadState.FAILED else RecentsReadState.LOADED"))
        // the state lands with the publication, after the truncation hint keeps its retain rule
        assertTrue(publication.indexOf("_callLogsReadState.value =") > publication.indexOf("if (sipLogs != null) {"))
    }

    @Test
    fun recentsTabEmptyAreaFollowsTheReadState() {
        assertTrue(tab.contains("readState: RecentsReadState = RecentsReadState.LOADED,"))
        assertTrue(tab.contains("RecentsReadState.LOADING -> RecentsStateLoading()"))
        assertTrue(tab.contains("readState == RecentsReadState.FAILED -> Text("))
        assertTrue(tab.contains("R.string.recents_read_error"))
        assertTrue(tab.contains("else -> Text("))
        assertTrue(tab.contains("R.string.recents_empty"))
        assertTrue(tab.contains("Modifier.testTag(\"recents_loading\")"))
        assertTrue(tab.contains("R.string.recents_loading_title"))
    }

    @Test
    fun mainActivityWiresTheReadStateIntoRecentsTab() {
        assertTrue(main.contains("val callLogsReadState by app.callLogRepository.callLogsReadState.collectAsState()"))
        assertTrue(main.contains("readState = callLogsReadState,"))
        assertTrue(main.contains("noCallAccessNote = if (!isDefaultDialer) R.string.recents_no_phone_app else null"))
    }
}
