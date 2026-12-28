package org.evensteven.asrbench

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.speech.RecognitionService
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

/**
 * One engine per launch, so memory and crashes stay separate:
 *   am start -W -n org.evensteven.asrbench/.BenchActivity --es engine moonshine --ei n 24
 * In: files/wav, files/models/<engine>. Out: files/results/<engine>.json, rewritten after every clip.
 * Plays nothing, records nothing.
 */
class BenchActivity : Activity() {
    @Volatile private var running = false
    private lateinit var view: TextView

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // ML Kit works only in the foreground
        view = TextView(this).apply { textSize = 16f; setPadding(40, 160, 40, 40) }
        setContentView(view); go(intent)
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); go(i) }

    private fun say(s: String) { Log.i(TAG, s); runOnUiThread { view.text = s } }

    private fun batteryC() = (registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1) / 10.0

    private fun batteryPct() = getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

    private fun heat() = JSONObject().put("batteryC", batteryC()).put("batteryPct", batteryPct())
        .put("thermalStatus", getSystemService(PowerManager::class.java).currentThermalStatus)

    private fun version(p: String) = runCatching { packageManager.getPackageInfo(p, 0).versionName }.getOrNull() ?: "not installed"

    private fun engine(name: String, i: Intent, results: File): Engine {
        val threads = i.getIntExtra("threads", 4); val dl = i.getBooleanExtra("download", false)
        val models = File(filesDir, "models")
        return when {
            name == "moonshine" -> MoonshineEngine(File(models, name))
            name == "nemotron" -> NemotronEngine(File(models, name), threads)
            name == "parakeet" || name.startsWith("whisper-") && name.endsWith(".en") -> SherpaOfflineEngine(name, File(models, name), threads)
            name == "whisper-npu" -> WhisperNpuEngine(this, File(models, name), results)
            name == "mlkit-basic" -> MlKitEngine(false, dl)
            name == "mlkit-advanced" -> MlKitEngine(true, dl)
            name == "system-ondevice" -> SystemEngine(this, null, dl)
            name == "system-service" -> SystemEngine(this, ComponentName.unflattenFromString(i.getStringExtra("component")!!), dl)
            else -> error("unknown engine $name")
        }
    }

    private fun go(i: Intent) {
        val name = i.getStringExtra("engine") ?: return say("no engine given")
        if (running) return say("busy, ignored $name")
        running = true
        val label = i.getStringExtra("label") ?: name
        thread(name = "bench") {
            val results = File(filesDir, "results").apply { mkdirs() }
            val out = File(results, "$label.json")
            val r = JSONObject().put("engine", name).put("app", version(packageName))
                .put("device", "${Build.MODEL} ${Build.SOC_MODEL} sdk${Build.VERSION.SDK_INT}").put("utc", java.time.Instant.now().toString())
                .put("packages", JSONObject().also { p -> listOf("aicore", "tts", "as").forEach { p.put(it, version("com.google.android.$it")) } })
                .put("recognitionServices", JSONArray(packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
                    .map { it.serviceInfo.packageName + "/" + it.serviceInfo.name }))
                .put("before", heat())
            // --ez resume true keeps the good clips of an interrupted run and does only the rest.
            val old = if (!i.getBooleanExtra("resume", false)) emptyList() else runCatching {
                JSONObject(out.readText()).takeIf { it.getString("engine") == name }?.getJSONArray("clips")
                    ?.let { a -> List(a.length()) { a.getJSONObject(it) } }?.filter { it.getJSONArray("errors").length() == 0 }
            }.getOrNull().orEmpty()
            val done = old.map { it.getString("clip") }.toSet(); r.put("resumedClips", done.size)
            val clips = JSONArray(old); r.put("clips", clips); val errors = JSONArray(); r.put("errors", errors)
            fun save() { File(results, "$label.tmp").let { it.writeText(r.toString(1)); it.renameTo(out) } }
            var peak = Debug.getPss(); r.put("pssAtStartKb", peak); var sample = true
            val sampler = thread(name = "pss") { while (sample) { peak = maxOf(peak, Debug.getPss()); Thread.sleep(500) } }
            var e: Engine? = null
            try {
                val info = JSONObject(); r.put("load", info); save(); say("$label loading")
                val t = now(); val eng = engine(name, i, results); e = eng
                r.put("hardware", eng.hardware).put("finalMeans", eng.finalMeans)
                eng.load(info); r.put("loadMs", now() - t)
                val limit = i.getIntExtra("maxTempTenths", 370) / 10.0
                val wavs = File(filesDir, "wav").listFiles { f -> f.name.endsWith(".wav") }!!.sortedBy { it.name }
                    .filter { it.name.substring(1, 3).toInt() < i.getIntExtra("n", 24) }
                val all = wavs.map { Clip(it.nameWithoutExtension, wav(it)) } +
                    (if (i.getBooleanExtra("silence", true)) listOf(Clip("silence60", ShortArray(60 * RATE))) else emptyList())
                // Discarded warm-up of 1 s, so the first clip does not carry one-off start costs.
                runCatching { eng.run(Clip("warmup", ShortArray(RATE)), Capture()) }.onFailure { errors.put("warmup: $it") }
                for (c in all) {
                    if (c.name in done) continue
                    if (batteryPct() < i.getIntExtra("minBattery", 30)) { errors.put("stopped before ${c.name}: battery ${batteryPct()} %"); break }
                    if (batteryC() >= limit) { errors.put("stopped before ${c.name}: battery ${batteryC()} C, limit $limit"); break }
                    say("$label ${clips.length() + 1}/${all.size} ${c.name}")
                    val cap = Capture()
                    try { eng.run(c, cap) } catch (x: Throwable) { cap.error(Log.getStackTraceString(x).take(1500)) }
                    clips.put(JSONObject().put("clip", c.name).put("sec", c.seconds).put("text", cap.text())
                        .put("firstTextMs", if (cap.firstTextAt < 0) JSONObject.NULL else cap.firstTextAt - c.startedAt)
                        .put("finalDelayMs", if (cap.lastFinalAt < 0 || c.speechEndAt < 0) JSONObject.NULL else cap.lastFinalAt - c.speechEndAt)
                        .put("busyMs", if (cap.busyMs < 0) JSONObject.NULL else cap.busyMs).put("maxLagMs", cap.maxLagMs)
                        .put("batteryC", batteryC()).put("errors", cap.errors).put("notes", cap.notes))
                    r.put("peakPssKb", peak).put("after", heat()); save()
                }
            } catch (x: Throwable) { errors.put(Log.getStackTraceString(x).take(3000)) }
            runCatching { e?.close() }.onFailure { errors.put("close: $it") }
            sample = false; sampler.join()
            r.put("peakPssKb", peak).put("after", heat()).put("finished", true); save()
            running = false; say("DONE $label clips=${clips.length()} errors=${errors.length()}")
        }
    }

    private fun wav(f: File): ShortArray {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN); var p = 12
        while (true) {
            val id = String(ByteArray(4) { k -> b.get(p + k) }); val n = b.getInt(p + 4)
            if (id == "fmt ") check(b.getShort(p + 10).toInt() == 1 && b.getInt(p + 12) == RATE && b.getShort(p + 22).toInt() == 16) { "${f.name}: not 16 kHz mono PCM16" }
            if (id == "data") return ShortArray(n / 2) { k -> b.getShort(p + 8 + 2 * k) }
            p += 8 + n + (n and 1)
        }
    }

    companion object { const val TAG = "ASRBENCH" }
}
