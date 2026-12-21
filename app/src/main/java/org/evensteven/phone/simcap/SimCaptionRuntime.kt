package org.evensteven.phone.simcap

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import android.util.Log
import org.evensteven.phone.simcap.adb.AdbKeyStore
import org.evensteven.phone.simcap.adb.WirelessDebugPairing
import org.evensteven.phone.simcap.captions.CaptionStore
import org.evensteven.phone.simcap.captions.ChunkedAsrTranscriber
import org.evensteven.phone.simcap.captions.UtteranceRecognizer
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.phone.sip.TranscriptionEngine
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * App-wide wiring of the prototype. One switch ([isEnabled], off by default, in
 * its own prefs file): when off the controller never touches adb, audio or the
 * recogniser. No audio is stored; captions live in memory for the current call.
 */
class SimCaptionRuntime(private val context: Context) {
    private val prefs = context.getSharedPreferences("simcap", Context.MODE_PRIVATE)
    val keys = AdbKeyStore(context)
    val pairing = WirelessDebugPairing(context, keys)
    val captions = CaptionStore()
    private val _status = MutableStateFlow<CaptionStatus>(CaptionStatus.Off)
    val status: StateFlow<CaptionStatus> get() = _status

    fun isEnabled() = prefs.getBoolean("enabled", false)
    fun setEnabled(on: Boolean) { prefs.edit().putBoolean("enabled", on).apply(); controller.onEnabledChanged() }
    fun isKeeperEnabled() = prefs.getBoolean("keeper", false)
    fun setKeeperEnabled(on: Boolean) { prefs.edit().putBoolean("keeper", on).apply() }
    var lastConnectPort: Int?
        get() = prefs.getInt("port", -1).takeIf { it > 0 }
        set(v) { prefs.edit().putInt("port", v ?: -1).apply() }
    fun isPaired() = prefs.getBoolean("paired", false)

    private val executor = Executors.newSingleThreadExecutor { Thread(it, "simcap-ctl").apply { isDaemon = true } }

    val controller = SimCaptionController(
        enabled = ::isEnabled,
        backend = AdbHelperBackend(context, pairing, { lastConnectPort }, { lastConnectPort = it }, ::keepWirelessDebugOn),
        engineFactory = { listener ->
            TranscriptionEngine(
                listOf(ChunkedAsrTranscriber(TranscriptionBackendId.WHISPER_CPP, WhisperCppRecognizer(context), listener)),
                listener,
            )
        },
        captions = captions,
        executor = executor,
        onStatus = { _status.value = it; Log.w(TAG, "status=${it.javaClass.simpleName}") },
    ).also { _status.value = it.status }

    /** Runs on a worker: pair using the code and port the user reads off the Wireless debugging dialog. */
    fun pairNow(port: Int, code: String): Result<Unit> = runCatching {
        pairing.pair(port, code)
        prefs.edit().putBoolean("paired", true).apply()
    }

    val modelStore = SpeechModelStore(File(context.filesDir, "models"))

    /** Worker-thread download of the speech model after the user's tap. */
    fun downloadModel(onProgress: (Long) -> Unit): Result<Unit> = runCatching {
        val c = java.net.URL(SpeechModelStore.TINY_EN.url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000
        modelStore.install(c.inputStream, onProgress)
    }

    fun forgetPairing() { keys.forget(); prefs.edit().putBoolean("paired", false).remove("port").apply() }

    fun canWriteSecure() = context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** Step 4: turn Wireless debugging back on if the user granted WRITE_SECURE_SETTINGS once. */
    fun keepWirelessDebugOn() {
        val cr = context.contentResolver
        val on = Settings.Global.getInt(cr, "adb_wifi_enabled", 0) == 1
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val wifi = cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        when (WirelessDebugKeeper.decide(isKeeperEnabled(), on, canWriteSecure(), wifi)) {
            WirelessDebugKeeper.Decision.ENABLE -> {
                runCatching { Settings.Global.putInt(cr, "adb_wifi_enabled", 1) }
                val v = Settings.Global.getInt(cr, "adb_wifi_enabled", 0)
                Log.w(TAG, "keeper write -> ${WirelessDebugKeeper.verify(v)}")
                Thread.sleep(1500) // adbd needs a moment to publish the new port
            }
            else -> Unit
        }
    }

    companion object { private const val TAG = "SimCaptionRuntime" }
}

/**
 * whisper.cpp recogniser: JNI library `libwhisper_jni.so` (built from pinned
 * whisper.cpp by app/src/main/cpp) plus the tiny.en model that the user
 * downloads once ([SpeechModelStore]). While either is missing it reports why and
 * the controller refuses to open the privileged capture.
 */
class WhisperCppRecognizer(private val context: Context) : UtteranceRecognizer {
    private val store = SpeechModelStore(File(context.filesDir, "models"))
    private val model get() = store.file
    private val loaded: Boolean by lazy { runCatching { System.loadLibrary("whisper_jni") }.isSuccess }
    private var ctx = 0L

    override fun availability(): String? = when {
        !loaded -> "native runtime not bundled (libwhisper_jni.so missing)"
        !store.isInstalled() -> "speech model not downloaded (${model.name}, 78 MB): tap Download in settings"
        else -> null
    }

    override fun transcribe(pcm16k: ShortArray): String {
        if (ctx == 0L) ctx = nativeInit(model.absolutePath)
        return nativeTranscribe(ctx, pcm16k)
    }

    private external fun nativeInit(modelPath: String): Long
    private external fun nativeTranscribe(ctx: Long, pcm: ShortArray): String
}
