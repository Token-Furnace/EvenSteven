package org.evensteven.phone.service.npucaption

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * The small interface the NPU caption engine and the settings screens use
 * (#834). Everything pack-specific lives in [NpuModelPacks]; swapping the model
 * means editing that table and its licence assets, not this file.
 *
 * - [mayLoad] gates the engine: acceptance recorded (when the licence needs it)
 *   and the pack staged.
 * - [NpuModelProvisioner] starts/cancels the download; it refuses to unpack
 *   under a lease and refuses to download without acceptance.
 * - [acceptance] records section 5; removal keeps the record but stamps it.
 */
object NpuCaptionModel {

    fun selected(): NpuModelPack = NpuModelPacks.selected()

    fun unselected(): NpuModelPack? = NpuModelPacks.unselected()

    /** The pack for a chip from the chip table, or null when unsupported. */
    fun packForChip(chip: String): NpuModelPack? =
        NpuChips.SUPPORTED.firstOrNull { it.chip.equals(chip, ignoreCase = true) }
            ?.let { NpuModelPacks.ALL.firstOrNull { p -> p.id == it.packId } }

    fun modelDir(context: Context, pack: NpuModelPack): File =
        File(context.filesDir, "models/${pack.dirName}")

    fun archiveFile(context: Context, pack: NpuModelPack): File =
        File(context.filesDir, "models/.npu-archive-${pack.id}.tar.bz2")

    /** True when the pack's licence asset is present, so it may be selected. */
    fun licenceAssetPresent(context: Context, pack: NpuModelPack): Boolean =
        runCatching { context.assets.open(pack.licence.assetPath)?.close() }.isSuccess

    /**
     * Pure selection check against an assets directory (tests); the app uses
     * [selectablePack]. The EN pack refuses selection while its licence asset
     * is missing.
     */
    fun selectableFromAssets(assetsRoot: File, pack: NpuModelPack = selected()): NpuModelPack? =
        if (File(assetsRoot, pack.licence.assetPath).isFile) pack else null

    /**
     * The pack the app may actually select: null while its licence asset is
     * missing (the EN pack refuses selection until NVIDIA's licence text ships).
     */
    fun selectablePack(context: Context, pack: NpuModelPack = selected()): NpuModelPack? =
        if (licenceAssetPresent(context, pack)) pack else null

    /** The licence text shown to the user, read from the asset, offline. */
    fun licenceText(context: Context, pack: NpuModelPack): String =
        context.assets.open(pack.licence.assetPath).bufferedReader().use { it.readText() }

    /** The notice line/attribution asset of the licence. */
    fun noticeText(context: Context, pack: NpuModelPack): String =
        context.assets.open(pack.licence.noticeAsset).bufferedReader().use { it.readText() }

    fun licenceFingerprint(context: Context, pack: NpuModelPack): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(licenceText(context, pack).toByteArray(Charsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** The acceptance record store, in private storage outside backups. */
    fun store(context: Context): NpuAcceptanceStore =
        NpuAcceptanceStore(File(context.noBackupFilesDir, "npu-acceptance"))

    fun recordKey(pack: NpuModelPack): String =
        NpuAcceptance.key(pack.licence.id, pack.licence.version, pack.id)

    /** True while acceptance stands for exactly this licence id + version + pack id. */
    fun acceptanceRecorded(context: Context, pack: NpuModelPack): Boolean {
        val record = store(context).load(recordKey(pack)) ?: return false
        return NpuAcceptance.accepted(record)
    }

    /** The settings line "You accepted … on …", or null before acceptance or after removal. */
    fun acceptedLine(context: Context, pack: NpuModelPack): String? {
        val record = store(context).load(recordKey(pack)) ?: return null
        if (!NpuAcceptance.accepted(record)) return null
        val date = record.acceptedAt.take(10)
        return context.getString(
            org.evensteven.phone.R.string.npu_settings_accepted,
            pack.licence.id,
            pack.licence.version,
            date,
        )
    }

    /**
     * Records acceptance (licence-B.md section 5) before the download starts:
     * licence name and version, the SHA-256 fingerprint of the licence text
     * shown, summary version and language, model name and file fingerprints,
     * date and time with time zone, app version.
     */
    fun recordAcceptance(
        context: Context,
        pack: NpuModelPack,
        summaryVersion: String = "1",
        summaryLanguage: String = "en",
    ) {
        val stamp = java.time.OffsetDateTime.now().toString()
        val record = NpuAcceptanceRecord(
            licenceId = pack.licence.id,
            licenceVersion = pack.licence.version,
            packId = pack.id,
            licenceFingerprint = licenceFingerprint(context, pack),
            summaryVersion = summaryVersion,
            summaryLanguage = summaryLanguage,
            modelFiles = NpuAcceptance.fileFingerprints(pack),
            acceptedAt = stamp,
            appVersion = appVersion(context),
        )
        store(context).save(recordKey(pack), record)
    }

    /** Marks the kept record with the removal date; downloading again asks again. */
    fun markRemoved(context: Context, pack: NpuModelPack) {
        val store = store(context)
        val record = store.load(recordKey(pack)) ?: return
        store.save(recordKey(pack), record.copy(removedAt = java.time.OffsetDateTime.now().toString()))
    }

    private fun appVersion(context: Context): String =
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
        }.getOrDefault("?")

    /**
     * The engine gate: the model may load only with acceptance in place (when
     * the licence needs it) and the pack staged on disk.
     */
    fun mayLoad(context: Context, pack: NpuModelPack = selected()): Boolean {
        if (pack.licence.needsAcceptance && !acceptanceRecorded(context, pack)) return false
        return NpuModelDownloader.staged(modelDir(context, pack), pack)
    }
}
