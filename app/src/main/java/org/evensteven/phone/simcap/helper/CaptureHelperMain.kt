package org.evensteven.phone.simcap.helper

import android.annotation.SuppressLint
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioFormat
import android.media.AudioRecord
import android.os.Looper
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Entry point of the privileged helper. Launched by the app over its own paired
 * wireless-debugging adb connection, so it runs as uid 2000 (shell):
 *
 *   CLASSPATH=<EvenSteven base.apk> app_process /system/bin \
 *       org.evensteven.phone.simcap.helper.CaptureHelperMain
 *
 * (same trick as scrcpy-server: code lives in the app's APK, no second app.)
 * stdout (the adb `exec:` stream) carries [HelperProtocol] frames; stdin
 * carries 1-byte commands: 'Q' quit, 'M' switch to VOICE_CALL mix. EOF on stdin
 * or a write failure on stdout = the app is gone: stop recording and exit.
 * Nothing is written to disk and nothing listens on a socket.
 *
 * Device status: compiled and unit-tested only for its pure parts
 * ([AudioSourcePlan], [HelperProtocol]); the AudioRecord/shell-context path is
 * modelled on scrcpy's server and was proven by scrcpy, NOT by this class.
 */
object CaptureHelperMain {
    private const val CHUNK_MS = 20

    @JvmStatic
    fun main(args: Array<String>) {
        val out = System.out
        val stdin = System.`in`
        val send = { b: ByteArray -> synchronized(out) { HelperProtocol.write(out, b) } }
        try {
            run(stdin, out, send)
        } catch (t: Throwable) {
            runCatching { send(HelperProtocol.text(FrameType.ERROR, "helper: ${t.javaClass.simpleName}: ${t.message}")) }
        }
        System.exit(0)
    }

    private fun run(stdin: InputStream, out: OutputStream, send: (ByteArray) -> Unit) {
        val ctx = ShellContext.create()
        val stop = AtomicBoolean(false)
        val wantMix = AtomicBoolean(false)
        Thread({
            try {
                while (true) {
                    when (stdin.read()) {
                        -1, 'Q'.code -> { stop.set(true); return@Thread }
                        'M'.code -> wantMix.set(true)
                    }
                }
            } catch (_: Throwable) { stop.set(true) }
        }, "cmd").apply { isDaemon = true; start() }

        // Try 16 kHz first (what the recogniser wants), then 48 kHz.
        for (rate in intArrayOf(16000, 48000)) {
            val records = HashMap<Int, AudioRecord>()
            val sel = AudioSourcePlan.select({ src ->
                val r = build(ctx, src, rate)
                if (r != null) records[src] = r
                r != null
            })
            if (!sel.ok) { records.values.forEach { it.release() }; if (rate == 48000) {
                send(HelperProtocol.text(FrameType.ERROR, "no call audio source opened: " + sel.notes.joinToString("; ")))
                return
            } else continue }
            send(HelperProtocol.hello(rate, sel.mask))
            sel.notes.forEach { send(HelperProtocol.text(FrameType.STATUS, it)) }
            pump(records, rate, stop, wantMix, send, ctx)
            return
        }
    }

    private fun pump(records: HashMap<Int, AudioRecord>, rate: Int, stop: AtomicBoolean, wantMix: AtomicBoolean,
                     send: (ByteArray) -> Unit, ctx: Context) {
        val threads = ArrayList<Thread>()
        val frame = rate * CHUNK_MS / 1000
        val live = HashMap(records)
        fun reader(src: Int, rec: AudioRecord) = Thread({
            val buf = ShortArray(frame)
            try {
                while (!stop.get()) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n < 0) { send(HelperProtocol.text(FrameType.ERROR, "read error $n on ${AudioSourcePlan.name(src)}")); break }
                    if (n > 0) send(HelperProtocol.pcm(AudioSourcePlan.sideOf(src), buf, n))
                }
            } catch (_: Throwable) { stop.set(true) }
        }, "rec-$src").apply { start() }
        live.forEach { (s, r) -> threads += reader(s, r) }
        var mixStarted = false
        while (!stop.get()) {
            if (wantMix.get() && !mixStarted) {
                mixStarted = true
                val mix = build(ctx, AudioSourcePlan.VOICE_CALL, rate)
                if (mix != null) { live[AudioSourcePlan.VOICE_CALL] = mix; threads += reader(AudioSourcePlan.VOICE_CALL, mix)
                    send(HelperProtocol.text(FrameType.STATUS, "switched: VOICE_CALL mix added")) }
                else send(HelperProtocol.text(FrameType.STATUS, "VOICE_CALL mix unavailable"))
            }
            try { Thread.sleep(100) } catch (_: InterruptedException) { break }
        }
        stop.set(true)
        live.values.forEach { runCatching { it.stop() }; runCatching { it.release() } }
        threads.forEach { runCatching { it.join(500) } }
        runCatching { send(HelperProtocol.end()) }
    }

    /** Builds and starts an AudioRecord attributed to com.android.shell; null when it cannot initialise. */
    @Suppress("MissingPermission")
    private fun build(ctx: Context, source: Int, rate: Int): AudioRecord? = try {
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val b = AudioRecord.Builder().setAudioSource(source).setAudioFormat(fmt)
            .setBufferSizeInBytes(maxOf(minBuf, rate * 2 / 2))
        // Hidden Builder#setContext(Context): attribution must say com.android.shell (as scrcpy's FakeContext).
        runCatching { b.javaClass.getMethod("setContext", Context::class.java).invoke(b, ctx) }
        val r = b.build()
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); null }
        else { r.startRecording(); if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r else { r.release(); null } }
    } catch (_: Throwable) { null }
}

/**
 * A Context claiming to be the shell package, built from a fabricated
 * ActivityThread exactly as scrcpy's server does (reflection on hidden APIs;
 * works because the process runs as shell/uid 2000 under app_process).
 */
internal object ShellContext {
    const val PACKAGE = "com.android.shell"
    const val SHELL_UID = 2000

    fun create(): Context {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
        val atClass = Class.forName("android.app.ActivityThread")
        val ctor = atClass.getDeclaredConstructor().apply { isAccessible = true }
        val thread = ctor.newInstance()
        atClass.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
        atClass.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(thread, true)
        val system = atClass.getDeclaredMethod("getSystemContext").invoke(thread) as Context
        return object : ContextWrapper(system) {
            override fun getPackageName() = PACKAGE
            override fun getOpPackageName() = PACKAGE
            override fun getApplicationContext(): Context = this
            @SuppressLint("NewApi")
            override fun getAttributionSource(): android.content.AttributionSource =
                android.content.AttributionSource.Builder(SHELL_UID).setPackageName(PACKAGE).build()
        }
    }
}
