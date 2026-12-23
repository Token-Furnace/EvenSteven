package org.evensteven.phone.service.npu

import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import org.evensteven.phone.service.NpuProtocol

/**
 * The bound service of the lab NPU captions service (#834). It lives in
 * this app's own `:npu` process, is not exported and needs no
 * permission; the binder handler only routes messages into the
 * engine's bounded queue and answers the handshake. Nothing here
 * touches EvenStevenApp state (its onCreate returns early in this
 * process), writes to disk, opens a socket, or logs audio or text.
 */
class NpuCaptionsService : Service() {

    private val files: NpuModelFiles by lazy { NpuModelFiles(applicationContext.filesDir) }
    private var engine: NpuEngine? = null

    private val handlerThread = HandlerThread("npu-service-main")
    private lateinit var handler: Handler
    private val messenger: Messenger by lazy { Messenger(handler) }

    @Volatile private var activeSessionId = -1

    override fun onCreate() {
        super.onCreate()
        handlerThread.start()
        handler = Handler(handlerThread.looper, ::onMessage)
        engine = NpuEngine(applicationContext, files)
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        activeSessionId = -1
        // Stamps the engine's idle window (destroy after 60 s without a
        // session); if this unbind was the last binding, onDestroy's
        // shutdown destroys the recognizer immediately instead.
        engine?.closeSession()
        return false
    }

    override fun onDestroy() {
        engine?.shutdown()
        engine = null
        handlerThread.quitSafely()
        super.onDestroy()
    }

    private fun onMessage(msg: Message): Boolean {
        val data: Bundle = msg.data ?: Bundle.EMPTY
        val sessionId = data.getInt(NpuProtocol.KEY_SESSION, -1)
        when (msg.what) {
            NpuProtocol.MSG_VERSION -> reply(msg.replyTo, NpuProtocol.MSG_VERSION, sessionId) {
                putInt(NpuProtocol.KEY_VERSION, NpuProtocol.VERSION)
            }

            NpuProtocol.MSG_CAN_RUN -> {
                val socOk = Build.SOC_MODEL?.trim()?.equals(SOC_MODEL, ignoreCase = true) == true
                val filesOk = files.present()
                val reason = when {
                    socOk && filesOk -> NpuProtocol.REASON_OK
                    !socOk -> NpuProtocol.REASON_DEVICE
                    else -> NpuProtocol.REASON_MODEL_FILES
                }
                reply(msg.replyTo, NpuProtocol.MSG_CAN_RUN, sessionId) {
                    putInt(NpuProtocol.KEY_VERSION, NpuProtocol.VERSION)
                    putBoolean(NpuProtocol.KEY_CAN_RUN, socOk && filesOk)
                    putInt(NpuProtocol.KEY_REASON, reason)
                }
            }

            NpuProtocol.MSG_OPEN -> {
                if (activeSessionId != -1 && activeSessionId != sessionId) {
                    reply(msg.replyTo, NpuProtocol.MSG_OPENED, sessionId) {
                        putBoolean(NpuProtocol.KEY_OK, false)
                        putString(NpuProtocol.KEY_ERROR, "IllegalStateException")
                    }
                } else {
                    activeSessionId = sessionId
                    engine?.open(sessionId, msg.replyTo)
                }
            }

            NpuProtocol.MSG_AUDIO -> {
                if (sessionId == activeSessionId) {
                    engine?.offerAudio(
                        sessionId,
                        data.getInt(NpuProtocol.KEY_SIDE, -1),
                        data.getByteArray(NpuProtocol.KEY_PCM) ?: ByteArray(0),
                        data.getInt(NpuProtocol.KEY_RATE, 0),
                    )
                }
            }

            NpuProtocol.MSG_FLUSH -> {
                if (sessionId == activeSessionId) {
                    engine?.offerFlush(sessionId, data.getInt(NpuProtocol.KEY_SIDE, -1))
                }
            }

            NpuProtocol.MSG_RESET_SIDE -> {
                if (sessionId == activeSessionId) {
                    engine?.offerReset(
                        sessionId,
                        data.getInt(NpuProtocol.KEY_SIDE, -1),
                        data.getInt(NpuProtocol.KEY_MODE, NpuProtocol.RESET_NEW_STREAM),
                    )
                }
            }

            NpuProtocol.MSG_CLOSE -> {
                if (sessionId == activeSessionId) {
                    activeSessionId = -1
                    engine?.offerClose(sessionId)
                }
            }
        }
        return true
    }

    private fun reply(
        target: Messenger?,
        what: Int,
        sessionId: Int,
        fill: Bundle.() -> Unit = {},
    ) {
        val replyTo = target ?: return
        val message = Message.obtain().apply {
            this.what = what
            data = Bundle().apply {
                putInt(NpuProtocol.KEY_SESSION, sessionId)
                fill()
            }
        }
        runCatching { replyTo.send(message) }
    }

    private companion object {
        const val SOC_MODEL = "SM8750"
    }
}
