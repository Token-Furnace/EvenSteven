package org.evensteven.phone.service.npucaption

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.service.LiveCaptionsSupport
import org.evensteven.phone.service.npuEngineBundled
import org.json.JSONObject

/**
 * Whether this phone is able to transcribe voicemail on its own processor (#1471).
 * Measured, never guessed: the cheap facts are asked before any download, the first
 * real file is timed after it, and two slow runs, two crashes or two silent answers in a
 * row switch the phone off until the app version or the fingerprint changes.
 *
 * The pure part ([CpuAbility]) is JVM-testable; [NpuCpuAbility] reads Android facts and
 * persists the verdict in private storage outside backups.
 */
data class CpuAbility(
    /** Pack id the measurement belongs to. */
    val packId: String,
    /** App version the measurement was made with. */
    val appVersion: String,
    /** Build.FINGERPRINT the measurement was made with. */
    val fingerprint: String,
    /** Milliseconds of work per second of audio, or null when never measured. */
    val msPerSecond: Long?,
    /** Slow runs, crashes or silent answers in a row since the last good run. */
    val strikes: Int,
    /** True while the phone is allowed to try. */
    val able: Boolean,
) {
    fun withStrike(): CpuAbility = run {
        val newStrikes = strikes + 1
        copy(strikes = newStrikes, able = newStrikes < MAX_STRIKES)
    }

    fun withTiming(msPerSecond: Long): CpuAbility =
        if (msPerSecond > SLOW_MS_PER_SECOND) withStrike().copy(msPerSecond = msPerSecond)
        else copy(msPerSecond = msPerSecond, strikes = 0, able = true)

    fun resetFor(version: String, fingerprint: String): CpuAbility =
        if (appVersion == version && this.fingerprint == fingerprint) this
        else copy(appVersion = version, fingerprint = fingerprint, strikes = 0, able = true, msPerSecond = null)

    fun toJson(): String = JSONObject()
        .put("packId", packId).put("appVersion", appVersion).put("fingerprint", fingerprint)
        .put("msPerSecond", msPerSecond ?: JSONObject.NULL)
        .put("strikes", strikes).put("able", able).toString()

    companion object {
        /** Slower than real time = more than 1000 ms of work per 1 s of audio. */
        const val SLOW_MS_PER_SECOND = 1000L
        const val MAX_STRIKES = 2

        fun fromJson(packId: String, json: String): CpuAbility = runCatching {
            JSONObject(json).run {
                CpuAbility(
                    packId = packId,
                    appVersion = optString("appVersion", "?"),
                    fingerprint = optString("fingerprint", ""),
                    msPerSecond = if (isNull("msPerSecond")) null else optLong("msPerSecond", -1L).takeIf { it >= 0 },
                    strikes = optInt("strikes", 0),
                    able = optBoolean("able", true),
                )
            }
        }.getOrDefault(CpuAbility(packId, "?", "", null, 0, true))
    }
}

object NpuCpuAbility {
    /** ~4 GB total RAM; 4 GB phones often report about 3.6e9 bytes. */
    private const val MIN_TOTAL_BYTES = 3_500_000_000L
    private const val FILE_NAME = "cpu-ability.json"

    /** Cheap facts asked before any download: arm64 (x86_64 too in debug), not low RAM,
     * at least about 4 GB total. No model, no download, no native load. */
    fun cheapFacts(context: Context): Boolean {
        // Engine-free and F-Droid builds have nothing that could run the model.
        if (!npuEngineBundled()) return false
        val abis = Build.SUPPORTED_ABIS.orEmpty()
        val arm64 = "arm64-v8a" in abis || (BuildConfig.DEBUG && "x86_64" in abis)
        if (!arm64) return false
        val activityManager = context.getSystemService(ActivityManager::class.java) ?: return false
        val memory = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memory)
        if (activityManager.isLowRamDevice) return false
        return memory.totalMem >= MIN_TOTAL_BYTES
    }

    fun appVersion(context: Context): String =
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
        }.getOrDefault("?")

    fun fingerprint(): String = Build.FINGERPRINT

    /** True when the pack's model is staged on disk, so the CPU engine may load it. */
    fun modelReady(context: Context, pack: NpuModelPack): Boolean =
        NpuModelDownloader.staged(NpuCaptionModel.modelDir(context, pack), pack)

    /** The pack id whose model transcribes voicemail on this phone: NPU when supported and
     * staged, else the CPU pack when it is staged and this phone is able; null when none.
     * [org.evensteven.phone.voicemail.VoicemailTranscripts] appends its RECIPE, so a message
     * is transcribed once per engine. */
    fun chosenEnginePackId(context: Context): String? {
        val app = context.applicationContext
        when (LiveCaptionsSupport.state.value) {
            // The speech chip is still being checked: every message would be read twice.
            LiveCaptionsSupport.State.UNKNOWN -> return null
            LiveCaptionsSupport.State.SUPPORTED -> if (NpuCaptionModel.mayLoad(app)) return NpuCaptionModel.selected().id
            LiveCaptionsSupport.State.UNSUPPORTED -> Unit
        }
        val cpuPack = NpuModelPacks.parakeetCpu() ?: return null
        if (!cheapFacts(app)) return null
        val ability = load(app, cpuPack)
        if (!ability.able) return null
        if (!modelReady(app, cpuPack)) return null
        return cpuPack.id
    }

    private fun file(context: Context) = File(context.noBackupFilesDir, FILE_NAME)

    /** The last saved verdict for [pack], reset when the app version or fingerprint changed. */
    fun load(context: Context, pack: NpuModelPack): CpuAbility {
        val raw = runCatching { file(context).readText() }.getOrNull()
        val parsed = if (raw == null) CpuAbility(pack.id, appVersion(context), fingerprint(), null, 0, true)
        else CpuAbility.fromJson(pack.id, raw)
        val current = parsed.resetFor(appVersion(context), fingerprint())
        if (current !== parsed) save(context, current)
        return current
    }

    /** Saves the verdict for [pack]. */
    fun save(context: Context, ability: CpuAbility) {
        runCatching { file(context).writeText(ability.toJson()) }
    }
}
