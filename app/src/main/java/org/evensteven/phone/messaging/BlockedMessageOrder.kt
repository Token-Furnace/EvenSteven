package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessage

/** Each store supplies insertion order. Compare timestamps only between stores. */
internal fun mergeBlockedMessages(first: List<VoipMessage>, second: List<VoipMessage>): List<VoipMessage> = buildList {
    var firstIndex = 0
    var secondIndex = 0
    while (firstIndex < first.size && secondIndex < second.size) {
        if (first[firstIndex].timestampMs <= second[secondIndex].timestampMs) {
            add(first[firstIndex++])
        } else {
            add(second[secondIndex++])
        }
    }
    addAll(first.subList(firstIndex, first.size))
    addAll(second.subList(secondIndex, second.size))
}
