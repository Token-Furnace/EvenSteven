package org.evensteven.phone.ui

data class MainShellPlan(
    val tab: MainTab,
    val fabAction: MainFabAction,
    val showDialpadSheet: Boolean,
    val showSettingsSheet: Boolean,
    val showContactCard: Boolean,
    val showLinePicker: Boolean,
    val showMessageThread: Boolean,
    val showNewMessageDialog: Boolean,
    val showFavoriteEditor: Boolean,
    val showStrictError: Boolean,
    val showCallFailure: Boolean
)

object MainShellFeatureBoundaries {
    fun plan(
        state: MainNavigationState,
        showSettingsSheet: Boolean,
        hasSelectedContact: Boolean,
        hasConversationForActiveThread: Boolean,
        showNewMessageDialog: Boolean,
        showAddFavoriteDialog: Boolean,
        hasEditingFavorite: Boolean,
        strictErrorPresent: Boolean,
        failurePresent: Boolean = false
    ): MainShellPlan = MainShellPlan(
        tab = state.tab,
        fabAction = state.fabAction(),
        showDialpadSheet = state.showDialpad,
        showSettingsSheet = showSettingsSheet,
        showContactCard = hasSelectedContact,
        showLinePicker = state.pendingLinePick != null,
        showMessageThread = state.activeMessageThreadKey != null && hasConversationForActiveThread,
        showNewMessageDialog = showNewMessageDialog,
        showFavoriteEditor = showAddFavoriteDialog || hasEditingFavorite,
        showStrictError = strictErrorPresent,
        showCallFailure = failurePresent
    )
}
