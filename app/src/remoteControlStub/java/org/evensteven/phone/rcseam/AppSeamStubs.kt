package org.evensteven.phone.rcseam

import android.content.Context
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// #remote-removal Play stub: no-op replacements for the app-side remote-control
// seam. The lab build compiles the real classes (SeamAliases typealiases); this
// tree is on the source path only for -PplayShip=true builds, so every
// entry-point call site (SipForegroundService init/keep-alives, EvenStevenApp,
// MainActivity banner/init) becomes a no-op while lab keeps the real impl.
object RcIntegration {
    fun startServer(context: Context): Boolean = false
    fun stopServer() {}
    fun enabledMarker(context: Context): File = File(context.filesDir, "rc-disabled")
    fun writeEnabledMarker(context: Context) {}
}

object RcServer {
    fun isEnabledNow(): Boolean = false
    fun stop() {}
    val isRunning: Boolean get() = false
}

object RcKeys {
    fun isEnabled(filesDir: File): Boolean = false
}

class RcStubHandler

class RcSessionManager {
    private val _state = MutableStateFlow(RcIndicatorState.INITIAL)
    val state: StateFlow<RcIndicatorState> = _state.asStateFlow()

    @Volatile
    var onStopRequested: (() -> Unit)? = null

    @Volatile
    var onEventStreamAutoEnable: ((Boolean) -> Unit)? = null

    val isBannerVisible: Boolean get() = false

    fun enable() {}
    fun stopAll() {}
}

class RcKeyStore(
    private val jsonFile: File,
    private val txtFile: File? = null,
) {
    data class AuthorizedKey(val keyId: String, val label: String)

    fun loadVerifierKeys(): Map<String, ByteArray> = emptyMap()
    fun listKeys(): List<AuthorizedKey> = emptyList()

    companion object {
        const val DIR_NAME = "remote-control"
        const val JSON_FILE_NAME = "authorized_keys.json"
        const val TXT_FILE_NAME = "authorized_keys.txt"
    }
}

object RcRegistry {
    @Volatile
    var sessionActive: Boolean = false
}

object RcDispatch {
    fun isRemoteDispatch(): Boolean = false
}
