package org.evensteven.phone

import org.evensteven.phone.telecom.DefaultDialerHelper
import org.evensteven.phone.voicemail.VisualVoicemail

// Reconcile a persisted opt-in after upgrade or role change without sending activation.
internal fun EvenStevenApp.initializeOptionalMailbox() {
    runCatching {
        VisualVoicemail.get(this).reconcileComponents()
        DefaultDialerHelper.registerDefaultDialerChangedReceiver(this) {
            VisualVoicemail.get(applicationContext).reconcileComponents()
        }
    }
}
