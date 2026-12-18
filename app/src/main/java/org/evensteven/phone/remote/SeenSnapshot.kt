package org.evensteven.phone.remote

/**
 * "Seen" export model for the remote-control JSON API (issue #489 slice A).
 *
 * Pure Kotlin (no Android/Compose types) so the semantics adapter, the
 * snapshot merge and the JSON writer are unit-testable on the JVM.
 * The adapter ([SeenSemanticsAdapter]) converts a Compose semantics tree
 * into [RawSeenNode]s; [toSeenNode] derives stable refs; [SeenSnapshot]
 * merges the tree with ViewModel-level state (route, dialog stack, call
 * and registration summaries) exactly as the API contract specifies.
 */

/** Plain extraction of one semantics node, before ref derivation. */
data class RawSeenNode(
    val testTag: String? = null,
    val role: String? = null,
    val text: String? = null,
    val value: String? = null,
    val contentDescription: String? = null,
    val stateDescription: String? = null,
    val toggleState: Boolean? = null,
    val selected: Boolean = false,
    val focused: Boolean = false,
    val disabled: Boolean = false,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    /** [left, top, right, bottom] in root coordinates, when known. */
    val bounds: IntArray? = null,
    val children: List<RawSeenNode> = emptyList(),
)

/** One exported element. [ref] is the address the API dispatch uses. */
data class SeenNode(
    val ref: String,
    val role: String,
    val text: String?,
    val value: String?,
    val contentDescription: String?,
    val stateDescription: String?,
    val tested: Boolean,
    val toggleState: Boolean?,
    val checked: Boolean?,
    val selected: Boolean,
    val focused: Boolean,
    val enabled: Boolean,
    val clickable: Boolean,
    val editable: Boolean,
    val bounds: IntArray?,
    val children: List<SeenNode> = emptyList(),
)

/**
 * Full seen-state for the current screen.
 *
 * [registrations] carries `accountId -> status label` entries (full
 * telemetry over the authenticated API per the #489 owner decision;
 * callers must not log this outside lab evidence).
 */
data class SeenSnapshot(
    val screen: String,
    val route: String?,
    val dialogStack: List<String>,
    val callState: String?,
    val registrations: Map<String, String>,
    val exportedAtMs: Long,
    val root: SeenNode,
)

private const val MAX_DEPTH = 64

/**
 * Derives exported nodes from raw extraction. Refs: the node's own
 * [RawSeenNode.testTag] when present, otherwise a path ref built from
 * ancestor refs/roles (`parent/role[index]`) so untagged nodes (a
 * shrinking slice-A interim, guarded by scripts/check_test_tags.py)
 * stay addressable but visibly unstable.
 */
fun RawSeenNode.toSeenNode(parentRef: String = "", index: Int = 0, depth: Int = 0): SeenNode {
    val tag = testTag?.takeIf { it.isNotBlank() }
    val ref = tag ?: buildString {
        if (parentRef.isNotEmpty()) append(parentRef).append('/')
        append(role ?: "node").append('[').append(index).append(']')
    }
    val kids = if (depth >= MAX_DEPTH) {
        emptyList()
    } else {
        children.mapIndexed { i, child -> child.toSeenNode(ref, i, depth + 1) }
    }
    return SeenNode(
        ref = ref,
        role = role ?: "node",
        text = text,
        value = value,
        contentDescription = contentDescription,
        stateDescription = stateDescription,
        tested = tag != null,
        toggleState = toggleState,
        checked = toggleState,
        selected = selected,
        focused = focused,
        enabled = !disabled,
        clickable = clickable,
        editable = editable,
        bounds = bounds,
        children = kids,
    )
}

fun SeenSnapshot.toJson(): String = buildString {
    append('{')
    append("\"screen\":").append(jsonString(screen))
    append(",\"route\":").append(jsonStringOrNull(route))
    append(",\"dialogStack\":").append(jsonStringArray(dialogStack))
    append(",\"callState\":").append(jsonStringOrNull(callState))
    append(",\"registrations\":{")
    var firstReg = true
    for ((accountId, status) in registrations.entries.sortedBy { it.key }) {
        if (!firstReg) append(',')
        firstReg = false
        append(jsonString(accountId)).append(':').append(jsonString(status))
    }
    append('}')
    append(",\"exportedAtMs\":").append(exportedAtMs)
    append(",\"root\":").append(root.toJson())
    append('}')
}

private fun SeenNode.toJson(): String = buildString {
    append('{')
    append("\"ref\":").append(jsonString(ref))
    append(",\"role\":").append(jsonString(role))
    append(",\"tested\":").append(tested)
    text?.let { append(",\"text\":").append(jsonString(it)) }
    value?.let { append(",\"value\":").append(jsonString(it)) }
    contentDescription?.let { append(",\"contentDescription\":").append(jsonString(it)) }
    stateDescription?.let { append(",\"stateDescription\":").append(jsonString(it)) }
    toggleState?.let { append(",\"toggleState\":").append(it) }
    checked?.let { append(",\"checked\":").append(it) }
    append(",\"selected\":").append(selected)
    append(",\"focused\":").append(focused)
    append(",\"enabled\":").append(enabled)
    append(",\"clickable\":").append(clickable)
    append(",\"editable\":").append(editable)
    bounds?.let { b ->
        append(",\"bounds\":[")
        b.joinTo(this, separator = ",")
        append(']')
    }
    append(",\"children\":[")
    children.joinTo(this, separator = ",") { it.toJson() }
    append("]}")
}

private fun jsonStringOrNull(value: String?): String = value?.let { jsonString(it) } ?: "null"

private fun jsonStringArray(values: List<String>): String =
    values.joinToString(separator = ",", prefix = "[", postfix = "]") { jsonString(it) }

internal fun jsonString(value: String): String = buildString {
    append('"')
    for (ch in value) {
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            else -> if (ch.code < 0x20) {
                append("\\u")
                append(ch.code.toString(16).padStart(4, '0'))
            } else {
                append(ch)
            }
        }
    }
    append('"')
}
