package org.evensteven.phone.ui.incall

import org.evensteven.phone.sip.MicReopenResult

/**
 * #1221 reopen: host-side outcome of the mid-call-grant capture reopen.
 * PENDING = reopen requested, outcome not yet known (notice must not clear);
 * INVOKED = engine accepted and performed it (notice clears); REFUSED =
 * nothing reopened (notice keeps the honest persisted Option-B state).
 */
enum class MicReopenOutcome {
    PENDING,
    INVOKED,
    REFUSED;

    companion object {
        fun from(result: MicReopenResult): MicReopenOutcome =
            if (result is MicReopenResult.Invoked) INVOKED else REFUSED
    }
}
