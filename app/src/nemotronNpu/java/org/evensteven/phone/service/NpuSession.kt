package org.evensteven.phone.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SystemClock
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.evensteven.phone.service.nemotron.NpuRetryPolicy

/**
 * The binder client of the NPU captions service (#834): handshake, one bounded
 * sending queue on its own thread, and an inbox the decoder thread drains.
 *
 * Nothing here runs on a call audio thread: the drain thread only enqueues
 * audio, one sender thread writes it to the binder, and binder replies land
 * on a private handler thread that only stores them. Text is read back by
 * [pollText] on the caption decoder thread, so caption events keep the
 * single-threaded delivery the leg core expects. Each session object has
 * a unique id, so a late binder message of an old session can never be
 * mistaken for this one (or the other way round in the service).
 */
internal class NpuSession(
    context: Context,
    private val policy: NpuRetryPolicy,
    private val log: (String) -> Unit,
) : NpuSideLink {
    data class TextMsg(val text: String, val passes: Long, val epoch: Int)

    private val appContext: Context = context.applicationContext
    val sessionId: Int = NEXT_SESSION_ID.incrementAndGet()

    private val closedFlag = AtomicBoolean(false)
    private val sync = Any()
    private val outQueue = LinkedBlockingDeque<OutMsg>(OUT_CAPACITY)
    private val unsentBySide = IntArray(2)
    private val textBySide = arrayOf(ArrayDeque<TextMsg>(), ArrayDeque<TextMsg>())
    private val errorsBySide = arrayOf(ArrayDeque<String>(), ArrayDeque<String>())
    private val finishedBySide = LongArray(2)

    @Volatile override var binderDead: Boolean = false
        private set
    @Volatile override var opened: Boolean = false
        private set
    @Volatile var latestLoad: Double = 0.0
        private set
    @Volatile var latestBusyMs: Double = 0.0
        private set
    @Volatile var loadSeq: Long = 0
        private set
    @Volatile var droppedAudio: Long = 0
        private set

    /**
     * The four handshake latches. A binder death or close must release ALL of
     * them: a handshake parked in any later await (version, canRun, opened)
     * must wake and fail on its result checks instead of burning the probe
     * deadline. The pure-Kotlin extraction lives in [HandshakeLatches] so this
     * lifetime is JVM-testable.
     */
    private val latches = HandshakeLatches()
    @Volatile private var service: Messenger? = null
    @Volatile private var connected = false
    @Volatile private var versionResult = -1
    @Volatile private var canRunResult = false
    @Volatile private var canRunReason = -1
    @Volatile private var openedOk = false
    @Volatile private var hardwareOk = false
    @Volatile private var selfTestResult: Int? = null

    /** The measured load of the last self-test, null when it was not measured. */
    @Volatile var selfTestLoad: Double? = null
        private set
    @Volatile private var fileResult: Pair<Int, String>? = null

    private val callbackThread = HandlerThread("npu-binder-in").apply { start() }
    private val callbackHandler = Handler(callbackThread.looper, ::onBinderMessage)
    private val clientMessenger: Messenger = Messenger(callbackHandler)

    private val connection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null) return
            // Re-check under sync: close() may land between bindService
            // returning and this callback. A connect that loses that
            // race must unbind again instead of leaking a live binding
            // on a closed session.
            val accepted = synchronized(sync) {
                if (closedFlag.get()) {
                    false
                } else {
                    service = Messenger(binder)
                    connected = true
                    latches.connected.countDown()
                    true
                }
            }
            if (!accepted) {
                runCatching { appContext.unbindService(connection) }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) { onBindLost() }

        override fun onBindingDied(name: ComponentName?) { onBindLost() }

        private fun onBindLost() {
            if (closedFlag.get()) return
            binderDead = true
            connected = false
            opened = false
            service = null
            // Release every latch, not just the connect one: a handshake
            // waiting on VERSION/CAN_RUN/OPEN must wake and fail on its result
            // checks rather than block until the probe deadline.
            latches.releaseAll()
        }
    }

    private val senderThread = Thread({ sendLoop() }, "npu-binder-out").apply {
        isDaemon = true
        start()
    }

    /** False when the in-app service cannot be bound at all. */
    fun bind(): Boolean {
        if (closedFlag.get()) return false
        // Same app, :npu process: explicit component, no action, no
        // permission and no package-visibility query needed.
        val intent = Intent().apply {
            component = ComponentName(appContext.packageName, NpuProtocol.SERVICE_CLASS)
        }
        return runCatching {
            appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.getOrElse {
            log("bind failed category=${it.javaClass.simpleName}")
            false
        }
    }

    /**
     * VERSION, CAN_RUN and OPEN inside one deadline (the probe budget).
     * Runs on the probing thread only. False means this attempt failed;
     * the caller applies [NpuRetryPolicy] (one retry, then unavailable).
     */
    fun handshake(deadlineMs: Long): Boolean {
        if (!awaitLatch(latches.connected, deadlineMs) || !connected || binderDead) {
            log("handshake no-connect binderDead=$binderDead closed=${closedFlag.get()}")
            return false
        }
        if (!sendDirect(message(NpuProtocol.MSG_VERSION, replyTo = true))) {
            log("handshake version send binderDead=$binderDead closed=${closedFlag.get()}")
            return false
        }
        if (!awaitLatchOrLog(latches.version, "version", deadlineMs)) return false
        if (versionResult != NpuProtocol.VERSION) {
            log("handshake version=$versionResult binderDead=$binderDead closed=${closedFlag.get()}")
            return false
        }
        if (!sendDirect(message(NpuProtocol.MSG_CAN_RUN, replyTo = true))) {
            log("handshake canRun send binderDead=$binderDead closed=${closedFlag.get()}")
            return false
        }
        if (!awaitLatchOrLog(latches.canRun, "canRun", deadlineMs)) return false
        if (!canRunResult) {
            log("handshake canRun=false reason=$canRunReason binderDead=$binderDead closed=${closedFlag.get()}")
            return false
        }
        if (!sendDirect(message(NpuProtocol.MSG_OPEN, replyTo = true))) {
            log("handshake open send binderDead=$binderDead closed=${closedFlag.get()}")
            return false
        }
        if (!awaitLatchOrLog(latches.opened, "opened", deadlineMs)) return false
        if (!openedOk) {
            log("handshake open failed binderDead=$binderDead closed=${closedFlag.get()}")
            return false
        }
        policy.noteProgress()
        return true
    }

    /**
     * Sends one file for transcription and waits for the answer: a
     * NpuProtocol.FILE_* value and the words, or null without an answer.
     */
    fun transcribe(path: String, deadlineMs: Long): Pair<Int, String>? {
        if (!awaitLatch(latches.connected, deadlineMs) || !connected || binderDead) return null
        val request = message(NpuProtocol.MSG_FILE, replyTo = true) {
            data.putString(NpuProtocol.KEY_PATH, path)
        }
        if (!sendDirect(request)) return null
        if (!awaitLatchOrLog(latches.file, "file", deadlineMs)) return null
        return fileResult
    }

    /**
     * CPU route: asks the service to time itself. The answer is one of the
     * NpuProtocol.SELF_TEST_* values, or null without an answer. Probing
     * thread only.
     */
    fun selfTest(deadlineMs: Long): Int? {
        if (!awaitLatch(latches.connected, deadlineMs) || !connected || binderDead) return null
        if (!sendDirect(message(NpuProtocol.MSG_SELF_TEST, replyTo = true))) return null
        if (!awaitLatchOrLog(latches.selfTest, "selfTest", deadlineMs)) return null
        return selfTestResult
    }

    /**
     * Hardware-only handshake (#834): VERSION, then the service loads the
     * QNN driver in the `:npu` process and answers. No CAN_RUN and no OPEN,
     * so no model files are needed - a supported phone without the model
     * still passes. Runs on the probing (background) thread only.
     */
    fun handshakeHardware(deadlineMs: Long): Boolean {
        if (!awaitLatch(latches.connected, deadlineMs) || !connected || binderDead) {
            log("hardware handshake no-connect binderDead=$binderDead closed=${closedFlag.get()}")
            return false
        }
        if (!sendDirect(message(NpuProtocol.MSG_VERSION, replyTo = true))) {
            log("hardware handshake version send binderDead=$binderDead closed=${closedFlag.get()}")
            return false
        }
        if (!awaitLatchOrLog(latches.version, "version", deadlineMs)) return false
        if (versionResult != NpuProtocol.VERSION) {
            log("hardware handshake version=$versionResult binderDead=$binderDead closed=${closedFlag.get()}")
            return false
        }
        if (!sendDirect(message(NpuProtocol.MSG_HARDWARE_PROBE, replyTo = true))) {
            log("hardware handshake probe send binderDead=$binderDead closed=${closedFlag.get()}")
            return false
        }
        if (!awaitLatchOrLog(latches.hardware, "hardware", deadlineMs)) return false
        if (!hardwareOk) {
            log("hardware handshake driver load failed binderDead=$binderDead closed=${closedFlag.get()}")
            return false
        }
        policy.noteProgress()
        return true
    }

    /**
     * Awaits one handshake latch and logs why the handshake stops when it does
     * not complete: the probe deadline expired, or a binder death released the
     * latch early (so the post-await result check fails with no reply).
     */
    private fun awaitLatchOrLog(latch: CountDownLatch, stage: String, deadlineMs: Long): Boolean {
        if (!awaitLatch(latch, deadlineMs)) {
            log("handshake $stage timeout binderDead=$binderDead closed=${closedFlag.get()}")
            return false
        }
        if (binderDead) {
            log("handshake $stage binder-dead binderDead=true closed=${closedFlag.get()}")
            return false
        }
        return true
    }

    /** Enqueues one audio chunk for [side]; never blocks. False means it was dropped (counted). */
    override fun enqueueAudio(side: Int, pcm: ByteArray, rateHz: Int): Boolean {
        if (closedFlag.get() || binderDead) return false
        val msg = message(NpuProtocol.MSG_AUDIO) {
            data.putInt(NpuProtocol.KEY_SIDE, side)
            data.putInt(NpuProtocol.KEY_RATE, rateHz)
            data.putByteArray(NpuProtocol.KEY_PCM, pcm)
        }
        synchronized(sync) {
            if (outQueue.size >= OUT_CAPACITY) {
                droppedAudio++
                return false
            }
            outQueue.add(OutMsg(msg, side, isAudio = true))
            unsentBySide[side]++
        }
        return true
    }

    /** Enqueues a control message (flush, reset); evicts the oldest audio instead of growing. */
    override fun enqueueControl(what: Int, side: Int, mode: Int) {
        if (closedFlag.get() || binderDead) return
        val msg = message(what) {
            data.putInt(NpuProtocol.KEY_SIDE, side)
            data.putInt(NpuProtocol.KEY_MODE, mode)
        }
        synchronized(sync) {
            while (outQueue.size >= OUT_CAPACITY) {
                val evicted = outQueue.poll() ?: break
                if (evicted.isAudio) {
                    droppedAudio++
                    unsentBySide[evicted.side]--
                } else {
                    outQueue.addFirst(evicted)
                    log("control queue full")
                    return
                }
            }
            outQueue.add(OutMsg(msg, side, isAudio = false))
        }
    }

    /** Drains the text passes received for [side], oldest first. Decoder thread only. */
    override fun pollText(side: Int): List<TextMsg> = synchronized(sync) {
        val inbox = textBySide[side]
        val drained = inbox.toList()
        inbox.clear()
        drained
    }

    /** The oldest pending error category for [side], or null. Decoder thread only. */
    override fun pollError(side: Int): String? = synchronized(sync) {
        errorsBySide[side].removeFirstOrNull()
    }

    override fun finishedSeq(side: Int): Long = synchronized(sync) { finishedBySide[side] }

    /** Drops everything received for [side] so far (its stream is being restarted). */
    override fun clearSide(side: Int) = synchronized(sync) {
        textBySide[side].clear()
        errorsBySide[side].clear()
    }

    fun hasWaitingAudio(): Boolean = synchronized(sync) {
        outQueue.isNotEmpty() || unsentBySide.any { it > 0 }
    }

    fun hasWaitingAudio(side: Int): Boolean = synchronized(sync) {
        unsentBySide[side] > 0 || outQueue.any { it.isAudio && it.side == side }
    }

    override fun isClosed(): Boolean = closedFlag.get()

    /**
     * Best-effort CLOSE, then stop this session's threads. Idempotent.
     * Latches are released so a handshake blocked in [handshake] wakes
     * and fails on its result checks (and on [connected]/[opened] now
     * being false); results are never faked by the countdowns.
     *
     * When the model was loaded, the unbind itself is delayed by the
     * idle window: a bound service keeps the `:npu` process (and its
     * recognizer) alive, so a call inside the window can reuse the
     * model instead of reloading it. The delayed unbind only drops
     * this session's own binding; a newer session's binding is
     * unaffected, and every message here is ignored from the CAS on.
     */
    fun close() {
        if (!closedFlag.compareAndSet(false, true)) return
        val wasOpened = opened && !binderDead
        runCatching {
            if (connected && !binderDead) service?.send(message(NpuProtocol.MSG_CLOSE))
        }
        connected = false
        opened = false
        latches.releaseAll()
        senderThread.interrupt()
        if (wasOpened) {
            callbackHandler.postDelayed({ releaseBinding() }, IDLE_UNBIND_MS)
        } else {
            releaseBinding()
        }
    }

    private fun releaseBinding() {
        runCatching { appContext.unbindService(connection) }
        callbackThread.quitSafely()
    }

    private data class OutMsg(val message: Message, val side: Int, val isAudio: Boolean)

    private fun onBinderMessage(msg: Message): Boolean {
        if (closedFlag.get()) return true
        val data: Bundle = msg.data ?: Bundle.EMPTY
        // Every message, handshake replies included, must carry this
        // session's id: the service echoes the id of each request, and
        // both sides are built together, so nothing legitimate lacks
        // it. A late message of a dead session is dropped here.
        if (data.getInt(NpuProtocol.KEY_SESSION, -1) != sessionId) {
            return true
        }
        when (msg.what) {
            NpuProtocol.MSG_VERSION -> {
                versionResult = data.getInt(NpuProtocol.KEY_VERSION, -1)
                policy.noteProgress()
                latches.version.countDown()
            }
            NpuProtocol.MSG_CAN_RUN -> {
                canRunResult = data.getBoolean(NpuProtocol.KEY_CAN_RUN, false)
                canRunReason = data.getInt(NpuProtocol.KEY_REASON, -1)
                policy.noteProgress()
                latches.canRun.countDown()
            }
            NpuProtocol.MSG_OPENED -> {
                openedOk = data.getBoolean(NpuProtocol.KEY_OK, false)
                if (openedOk) opened = true
                policy.noteProgress()
                latches.opened.countDown()
            }
            NpuProtocol.MSG_FILE_RESULT -> {
                fileResult = data.getInt(NpuProtocol.KEY_REASON, NpuProtocol.FILE_FAILED) to
                    data.getString(NpuProtocol.KEY_TEXT).orEmpty()
                latches.file.countDown()
            }
            NpuProtocol.MSG_SELF_TEST_RESULT -> {
                selfTestResult = data.getInt(NpuProtocol.KEY_REASON, NpuProtocol.SELF_TEST_NOT_RUN)
                selfTestLoad = if (data.containsKey(NpuProtocol.KEY_LOAD)) data.getDouble(NpuProtocol.KEY_LOAD) else null
                latches.selfTest.countDown()
            }
            NpuProtocol.MSG_HARDWARE_RESULT -> {
                hardwareOk = data.getBoolean(NpuProtocol.KEY_OK, false)
                policy.noteProgress()
                latches.hardware.countDown()
            }
            NpuProtocol.MSG_TEXT -> {
                val side = data.getInt(NpuProtocol.KEY_SIDE, -1)
                if (side == 0 || side == 1) {
                    synchronized(sync) {
                        // Re-check under the lock close() races with: a
                        // message that started before the CAS must not
                        // land in the inbox after the switch.
                        if (closedFlag.get()) return true
                        val inbox = textBySide[side]
                        if (inbox.size >= TEXT_INBOX_CAPACITY) inbox.removeFirst()
                        inbox.addLast(
                            TextMsg(
                                text = data.getString(NpuProtocol.KEY_TEXT).orEmpty(),
                                passes = data.getLong(NpuProtocol.KEY_PASSES, 0L),
                                epoch = data.getInt(NpuProtocol.KEY_SEQ, 0),
                            ),
                        )
                    }
                    policy.noteProgress()
                }
            }
            NpuProtocol.MSG_LOAD -> {
                latestLoad = data.getDouble(NpuProtocol.KEY_LOAD, 0.0)
                latestBusyMs = data.getDouble(NpuProtocol.KEY_BUSY_MS, 0.0)
                loadSeq++
                policy.noteProgress()
            }
            NpuProtocol.MSG_ERROR -> {
                val side = data.getInt(NpuProtocol.KEY_SIDE, -1)
                val category = data.getString(NpuProtocol.KEY_ERROR).orEmpty()
                synchronized(sync) {
                    if (closedFlag.get()) return true
                    // Bounded like the text inbox: a broken service must not
                    // grow this deque without limit between decoder polls.
                    fun offerError(target: Int) {
                        val inbox = errorsBySide[target]
                        if (inbox.size >= TEXT_INBOX_CAPACITY) inbox.removeFirst()
                        inbox.addLast(category)
                    }
                    if (side == 0 || side == 1) {
                        offerError(side)
                    } else {
                        offerError(0)
                        offerError(1)
                    }
                }
                policy.noteProgress()
            }
            NpuProtocol.MSG_FINISHED -> {
                val side = data.getInt(NpuProtocol.KEY_SIDE, -1)
                if (side == 0 || side == 1) {
                    synchronized(sync) {
                        if (closedFlag.get()) return true
                        finishedBySide[side]++
                    }
                    policy.noteProgress()
                }
            }
        }
        return true
    }

    private fun sendLoop() {
        while (true) {
            val out = try {
                outQueue.poll(50, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                if (closedFlag.get()) return
                continue
            }
            if (out == null) {
                if (closedFlag.get()) return
                continue
            }
            if (closedFlag.get()) return
            try {
                service?.send(out.message)
            } catch (e: DeadObjectException) {
                // Binder gone: release every handshake latch so a handshake
                // parked in an await wakes instead of blocking until the
                // probe deadline.
                failBinder()
            } catch (e: RemoteException) {
                failBinder()
            } catch (e: RuntimeException) {
                failBinder()
            } finally {
                if (out.isAudio) {
                    synchronized(sync) { unsentBySide[out.side]-- }
                }
            }
        }
    }

    private fun sendDirect(msg: Message): Boolean {
        if (closedFlag.get()) return false
        return try {
            service?.let { it.send(msg); true } ?: false
        } catch (e: DeadObjectException) {
            failBinder()
            false
        } catch (e: RemoteException) {
            failBinder()
            false
        }
    }

    /** The binder is gone: mark it and release every handshake latch. */
    private fun failBinder() {
        binderDead = true
        latches.releaseAll()
    }

    private fun awaitLatch(latch: CountDownLatch, deadlineMs: Long): Boolean {
        val remaining = deadlineMs - SystemClock.elapsedRealtime()
        if (remaining <= 0) return false
        return try {
            latch.await(remaining, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun message(what: Int, replyTo: Boolean = false, fill: Message.() -> Unit = {}): Message =
        Message.obtain().apply {
            this.what = what
            data = Bundle().apply {
                putInt(NpuProtocol.KEY_SESSION, sessionId)
            }
            if (replyTo) this.replyTo = clientMessenger
            fill()
        }

    private companion object {
        const val OUT_CAPACITY = 256
        const val TEXT_INBOX_CAPACITY = 128

        /** Same window as the engine's idle destroy (NpuEngine): keep the
         * binding, and with it the loaded recognizer, this long. */
        const val IDLE_UNBIND_MS = 60_000L

        val NEXT_SESSION_ID = AtomicInteger(0)
    }
}
