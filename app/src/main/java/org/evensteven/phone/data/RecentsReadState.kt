package org.evensteven.phone.data

/**
 * #1521: what the Recents read of the call history knows, so the tab can tell
 * "still reading" from "no calls" and never show the empty wording for a read
 * that has not finished or failed.
 *
 * [LOADING] from construction until the first refresh publishes; [LOADED] once
 * a publication landed (rows, or an authoritative empty after the read);
 * [FAILED] when the local SIP history read itself failed, so nothing
 * authoritative was read.
 */
enum class RecentsReadState {
    LOADING,
    LOADED,
    FAILED
}
