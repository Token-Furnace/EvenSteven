package org.evensteven.phone.model

data class FavoriteContact(
    val id: Long = 0,
    val name: String,
    val number: String,
    val pinnedLineKey: String = ""
) {
    val pinnedLineId: CallLineId?
        get() = CallLineId.fromStorageKey(pinnedLineKey)
}
