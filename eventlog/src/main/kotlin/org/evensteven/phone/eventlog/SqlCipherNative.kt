package org.evensteven.phone.eventlog

/**
 * Process-wide SQLCipher native core loader, shared by every encrypted
 * database in the foundation (event log and SIP accounts).
 *
 * sqlcipher-android README: "prior to using any portion of the SQLCipher for
 * Android library, the native SQLCipher core library must be loaded into the
 * running application process ... System.loadLibrary(\"sqlcipher\")".
 * Loading twice is harmless; the flag avoids repeated JNI lookups.
 */
internal object SqlCipherNative {
    @Volatile
    private var loaded = false

    fun ensure() {
        if (loaded) return
        synchronized(this) {
            if (!loaded) {
                System.loadLibrary("sqlcipher")
                loaded = true
            }
        }
    }
}

internal fun ensureSqlCipherLoaded() = SqlCipherNative.ensure()
