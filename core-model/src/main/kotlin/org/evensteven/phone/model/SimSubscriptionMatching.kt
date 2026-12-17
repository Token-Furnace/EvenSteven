// Package org.evensteven.phone.model: the :core-model boundary checker
// forbids app-layer packages (incl. phone.data) inside core-model (CI #223).
package org.evensteven.phone.model

// Public (not internal): :core-model is a separate Gradle module, so
// `internal` here would be invisible to the :app callers in SimDiscovery.
data class VoiceSubscription(val id: Int, val slot: Int, val label: String, val color: Int)

fun <T> matchSubscriptions(
    accounts: List<Pair<T, Int>>,
    active: List<VoiceSubscription>
): List<Pair<T, VoiceSubscription>> {
    val byId = active.filter { it.id >= 0 && it.id != Int.MAX_VALUE }
        .groupBy { it.id }
    val mapped = accounts.filter { it.second in byId }
    // Count before discarding duplicate rows so they cannot hide a conflicting mapping.
    val handleCounts = mapped.groupingBy { it.first }.eachCount()
    val handles = mapped.groupBy({ it.second }, { it.first })
    return handles.mapNotNull { (id, candidates) ->
        val account = candidates.singleOrNull() ?: return@mapNotNull null
        if (handleCounts[account] != 1) return@mapNotNull null
        val subscription = byId[id]?.singleOrNull() ?: return@mapNotNull null
        if (subscription.slot < 0) return@mapNotNull null
        account to subscription
    }.sortedBy { it.second.slot }
}
