package org.evensteven.phone.ui

import org.evensteven.phone.model.LineTransportKind

enum class MainTab(val index: Int) {
    FAVORITES(0),
    RECENTS(1),
    CONTACTS(2),
    MESSAGES(3);

    companion object {
        fun fromIndex(index: Int): MainTab =
            entries.firstOrNull { it.index == index } ?: RECENTS
    }
}

enum class RecentsFilter {
    ALL, MISSED, SIM, SIP
}

data class PendingLinePick(
    val number: String,
    val displayName: String,
    val filterKind: LineTransportKind? = null,
    val withVideo: Boolean = false,
    val fromIntent: Boolean = false
)

enum class MainFabAction {
    OPEN_DIALPAD,
    COMPOSE_NEW_MESSAGE
}

data class MainNavigationState(
    val tab: MainTab = MainTab.RECENTS,
    val showDialpad: Boolean = false,
    val dialpadNumber: String = "",
    val activeMessageThreadKey: String? = null,
    val pendingLinePick: PendingLinePick? = null,
    val recentsFilter: RecentsFilter = RecentsFilter.ALL,
    val selectedRecentKeys: Set<String> = emptySet()
) {
    fun applyIncomingEvent(event: IncomingIntentEvent): MainNavigationState = when {
        event.openMessageThreadKey.isNotBlank() -> copy(
            tab = MainTab.MESSAGES,
            showDialpad = false,
            activeMessageThreadKey = event.openMessageThreadKey
        )
        event.openLinePicker -> copy(
            pendingLinePick = PendingLinePick(event.dialNumber, event.dialNumber, fromIntent = true)
        )
        else -> copy(
            dialpadNumber = event.dialNumber,
            showDialpad = true
        )
    }

    fun selectTab(tab: MainTab): MainNavigationState = copy(
        tab = tab,
        selectedRecentKeys = if (tab != MainTab.RECENTS) emptySet() else selectedRecentKeys
    )

    fun changeRecentsFilter(f: RecentsFilter): MainNavigationState = copy(
        recentsFilter = f,
        selectedRecentKeys = emptySet()
    )

    fun toggleRecentSelection(key: String): MainNavigationState = copy(
        selectedRecentKeys = if (key in selectedRecentKeys) {
            selectedRecentKeys - key
        } else {
            selectedRecentKeys + key
        }
    )

    fun selectVisibleRecents(visibleKeys: Set<String>): MainNavigationState = copy(
        selectedRecentKeys = visibleKeys
    )

    fun clearRecentSelection(): MainNavigationState = copy(
        selectedRecentKeys = emptySet()
    )

    fun openDialpad(number: String = ""): MainNavigationState = copy(
        dialpadNumber = number,
        showDialpad = true
    )

    fun closeDialpad(): MainNavigationState = copy(
        showDialpad = false
    )

    fun openMessageThread(key: String): MainNavigationState = copy(
        activeMessageThreadKey = key
    )

    fun closeMessageThread(): MainNavigationState = copy(
        activeMessageThreadKey = null
    )

    fun onConversationDeleted(key: String): MainNavigationState = copy(
        activeMessageThreadKey = if (activeMessageThreadKey == key) null else activeMessageThreadKey
    )

    fun fabAction(): MainFabAction =
        if (tab == MainTab.MESSAGES) {
            MainFabAction.COMPOSE_NEW_MESSAGE
        } else {
            MainFabAction.OPEN_DIALPAD
        }
}

object MainNavigationDefaults {
    val DEFAULT_TAB: MainTab = MainTab.RECENTS

    fun initialShowDialpad(
        openDialpadOnStart: Boolean,
        hasIncomingEvent: Boolean
    ): Boolean = openDialpadOnStart && !hasIncomingEvent
}
