package org.evensteven.phone.lab

import android.os.Build
import android.os.SystemClock
import java.io.File
import java.util.Locale
import kotlin.system.exitProcess
import org.evensteven.phone.service.filetranscription.WavAudio
import org.evensteven.phone.service.npu.CaptionRecognizers
import org.evensteven.phone.service.npu.SpeechSpeedTest
import org.evensteven.phone.service.npucaption.CaptionBackend
import org.evensteven.phone.service.npucaption.CpuCaptions
import org.evensteven.phone.service.npucaption.NpuModelPacks
import org.json.JSONObject

/**
 * The capability check of #1543 without the app: `app_process` starts it from
 * the adb shell (scripts/caption-capability-check.py), so a phone can be
 * measured with nothing installed and no app data touched. Same recognizer,
 * clip and measure as the app. Prints one JSON line.
 *
 * Arguments: LIBS_DIR CLIP_WAV [MODEL_DIR, - for none] [npu|cpu]
 */
object CaptionCheckMain {

    @JvmStatic
    fun main(args: Array<String>) {
        val out = JSONObject()
        val ok = runCatching { check(args, out) }
            .onFailure { out.put("result", "ERROR").put("error", "${it.javaClass.simpleName}: ${it.message}") }
            .isSuccess
        println("CAPTION-CHECK $out")
        System.out.flush()
        exitProcess(if (ok) 0 else 1)
    }

    private fun check(args: Array<String>, out: JSONObject) {
        val libs = args[0]
        val clip = requireNotNull(WavAudio.parse(File(args[1]).readBytes())) { "clip is not a 16-bit PCM WAV" }
        val modelDir = args.getOrNull(2)?.takeIf { it != "-" }
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null
        val npuPack = soc?.let { NpuModelPacks.forChip(it) }
        val memory = File("/proc/meminfo").readLines().first { it.startsWith("MemTotal") }
            .filter { it.isDigit() }.toLong() * 1024
        out.put("phone", "${Build.MANUFACTURER} ${Build.MODEL}").put("android", Build.VERSION.RELEASE)
            .put("chip", soc ?: Build.HARDWARE).put("memory_bytes", memory)
            .put("npu_supported_chip", npuPack != null)
            .put(
                "cpu_route_allowed",
                CpuCaptions.eligible(true, CpuCaptions.nativeArm64(), Build.VERSION.SDK_INT, memory, npuPack != null),
            )

        val npu = when (args.getOrNull(3)) {
            "npu" -> true
            "cpu" -> false
            else -> npuPack != null
        }
        out.put("route", if (npu) "npu" else "cpu")
        if (npu) {
            val driver = runCatching { CaptionRecognizers.loadNpuDriver(libs) }
            out.put("npu_driver_loads", driver.isSuccess)
            driver.exceptionOrNull()?.let { out.put("npu_driver_error", it.message) }
        }
        if (modelDir == null) {
            out.put("result", "NOT_TIMED")
            return
        }

        val backend = if (npu) CaptionBackend.QNN else CaptionBackend.CPU
        val pack = NpuModelPacks.ALL.first { it.backend == backend }
        fun part(name: String) = File(modelDir, pack.files.first { it.name.startsWith(name) }.name).path
        val cpuset = File("/proc/self/cpuset").readText().trim()
        val loadStarted = SystemClock.elapsedRealtime()
        val recognizer = CaptionRecognizers.create(pack, libs, ::part)
        out.put("model", pack.id).put("model_load_ms", SystemClock.elapsedRealtime() - loadStarted)
            .put("cpuset", cpuset)
        val measured = checkNotNull(
            SpeechSpeedTest.measure(clip, newStream = { CaptionRecognizers.testStream(recognizer, pack.language) }),
        )
        recognizer.release()
        out.put("loads", measured.loads.joinToString(" ") { String.format(Locale.ROOT, "%.3f", it) })
            .put("load", measured.load).put("limit", SpeechSpeedTest.MAX_LOAD).put("text", measured.text)
            .put(
                "result",
                when {
                    SpeechSpeedTest.onSmallCoresOnly(cpuset) -> "NOT_MEASURED_SMALL_CORES"
                    !measured.fastEnough() -> "TOO_SLOW"
                    !measured.understood -> "WRONG_TEXT"
                    else -> "PASSED"
                },
            )
    }
}
