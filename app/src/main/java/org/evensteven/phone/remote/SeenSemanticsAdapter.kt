package org.evensteven.phone.remote

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.state.ToggleableState

/**
 * Converts a Compose semantics tree (unmerged) into [RawSeenNode]s for
 * the seen export (issue #489 slice A). Thin extraction only: all ref
 * derivation and JSON shaping lives in the pure [RawSeenNode.toSeenNode]
 * / [SeenSnapshot.toJson] layer so it stays JVM-unit-testable.
 *
 * Production capture (live `state.get` over the API transport) lands
 * with slice B; this adapter is exercised today by instrumentation
 * tests capturing `onRoot().fetchSemanticsNode()`.
 */
fun SemanticsNode.toRawSeenNode(): RawSeenNode {
    // Public merged config: on an unmerged-tree walk (fetchSemanticsNode
    // with useUnmergedTree, or an unmerged root) each node's config is
    // its own unmerged configuration. unmergedConfig is internal in 1.7.
    val config = this.config
    val bounds = boundsInRoot
    return RawSeenNode(
        testTag = config.orNull(SemanticsProperties.TestTag),
        role = config.orNull(SemanticsProperties.Role)?.toString()?.lowercase(),
        text = config.orNull(SemanticsProperties.Text)
            ?.joinToString(separator = "") { it.text }
            ?.takeIf { it.isNotEmpty() },
        value = config.orNull(SemanticsProperties.EditableText)?.text?.toString(),
        contentDescription = config.orNull(SemanticsProperties.ContentDescription)
            ?.firstOrNull(),
        stateDescription = config.orNull(SemanticsProperties.StateDescription),
        toggleState = when (config.orNull(SemanticsProperties.ToggleableState)) {
            ToggleableState.On -> true
            ToggleableState.Off -> false
            else -> null
        },
        selected = config.orNull(SemanticsProperties.Selected) == true,
        focused = config.orNull(SemanticsProperties.Focused) == true,
        disabled = config.orNull(SemanticsProperties.Disabled) != null,
        clickable = config.orNull(SemanticsActions.OnClick) != null,
        editable = config.orNull(SemanticsActions.SetText) != null ||
            config.orNull(SemanticsProperties.EditableText) != null,
        bounds = intArrayOf(
            bounds.left.toInt(),
            bounds.top.toInt(),
            bounds.right.toInt(),
            bounds.bottom.toInt(),
        ),
        children = children.map { it.toRawSeenNode() },
    )
}

/** SemanticsConfiguration operator-get throws when a key is absent (Compose 1.7). */
private fun <T> SemanticsConfiguration.orNull(key: SemanticsPropertyKey<T>): T? =
    try {
        this[key]
    } catch (e: Exception) {
        null
    }
