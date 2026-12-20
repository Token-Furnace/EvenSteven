package org.evensteven.phone.push

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock

/**
 * UnifiedPush AND_3 "raise to foreground": a distributor in the foreground binds here just before
 * it delivers a message, which lends this process foreground importance so that the wake-up may
 * start EvenSteven's SIP foreground service (Android 12+ forbids that from the background).
 * Being bound is the whole job.
 * See https://unifiedpush.org/developers/spec/android/#service-to-raise-to-the-foreground
 */
class RaiseToForegroundService : Service() {
    private val binder = Binder()

    override fun onBind(intent: Intent?): IBinder {
        PushBindState.onBound(SystemClock.elapsedRealtime())
        return binder
    }
}
