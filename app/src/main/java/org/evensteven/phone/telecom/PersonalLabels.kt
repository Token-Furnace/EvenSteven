package org.evensteven.phone.telecom

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.data.personalLabelFor
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.PeerIdentity

/**
 * The user's personal labels, kept in memory for call screens and notices
 * (#37). The call history store fills [all]; readers never wait for it, so a
 * label can not delay ringing. When the labels arrive or change during a call,
 * screens and notices follow [all]. Screening does not read this.
 */
object PersonalLabels {
    private val labels = MutableStateFlow<Map<String, String>>(emptyMap())
    val all: StateFlow<Map<String, String>> = labels.asStateFlow()

    fun publish(current: Map<String, String>) {
        labels.value = current
    }
}

/** Adds the user's label for [number]. A conference is not one caller and gets none. */
internal fun PeerIdentity.withPersonalLabel(
    number: String,
    source: CallerNameSource,
    labels: Map<String, String>,
): PeerIdentity = copy(
    personalLabel = if (source == CallerNameSource.CONFERENCE) null else personalLabelFor(number, labels)?.trim()
)
