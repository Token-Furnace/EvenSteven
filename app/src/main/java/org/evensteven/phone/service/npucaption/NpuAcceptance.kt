package org.evensteven.phone.service.npucaption

import java.io.File
import java.security.MessageDigest

/**
 * The record of acceptance (licence-B.md section 5), kept in the app's private
 * storage outside backups (#834). Keyed by licence id + licence version + pack
 * id, so swapping the pack or bumping the licence never reuses an old record.
 *
 * Removing the model keeps the record but stamps [removedAt]: the downloader
 * asks again afterwards ("Downloading again always asks again"), while
 * [NpuCaptionModel.mayLoad] stays false with the files gone anyway. The record
 * itself is never sent anywhere.
 */
data class NpuAcceptanceRecord(
    val licenceId: String,
    val licenceVersion: String,
    val packId: String,
    val licenceFingerprint: String,
    val summaryVersion: String,
    val summaryLanguage: String,
    val modelFiles: Map<String, String>,
    val acceptedAt: String,
    val appVersion: String,
    val removedAt: String? = null,
)

object NpuAcceptance {

    fun key(licenceId: String, licenceVersion: String, packId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("$licenceId|$licenceVersion|$packId".toByteArray(Charsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it) }.take(32)
    }

    /** True while a record for exactly this licence id + version + pack id stands unremoved. */
    fun accepted(record: NpuAcceptanceRecord?): Boolean =
        record != null && record.removedAt == null

    /** Files of the acceptance: the pack's pinned file name -> SHA-256, as recorded. */
    fun fileFingerprints(pack: NpuModelPack): Map<String, String> =
        pack.files.associate { it.name to it.sha256 }
}
