package org.evensteven.phone.model

/**
 * [PeerIdentity] of a call leg (#1489). [remoteName] is the call's own name
 * field, whose meaning [source] tells: a name the far end sent (SIP From,
 * carrier caller ID), a saved contact, or a local label. [sentName] is the
 * carrier's caller ID when a contact or built-in name took [remoteName].
 */
fun callPeer(
    contactName: String?,
    remoteName: String,
    sentName: String,
    number: String,
    source: CallerNameSource,
): PeerIdentity {
    if (source == CallerNameSource.CONFERENCE) return PeerIdentity(remoteName.ifBlank { null }, null, null)
    val fromFarEnd = source == CallerNameSource.SIP_FROM || source == CallerNameSource.NETWORK
    val sent = sentName.ifBlank { if (fromFarEnd) remoteName else "" }
    val known = contactName?.takeIf { it.isNotBlank() }
        ?: remoteName.takeIf { source == CallerNameSource.CONTACT || source == CallerNameSource.BUILT_IN }
    val peer = PeerIdentity.of(known, sent, number)
    // No name and no number: keep the local label ("Private number"), never a sent name.
    if (peer.title != null || fromFarEnd) return peer
    return peer.copy(title = remoteName.ifBlank { null })
}

fun UnifiedCallInfo.peer(contactName: String?): PeerIdentity =
    callPeer(contactName, remoteName, sentName, remoteNumber, nameSource)

fun SecondaryCallInfo.peer(contactName: String?): PeerIdentity =
    callPeer(contactName, remoteName, sentName, remoteNumber, nameSource)
