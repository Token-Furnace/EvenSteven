package org.evensteven.phone.service.mlkit

import org.evensteven.phone.sip.BackendAvailability

/**
 * ML Kit feature status mirrored from
 * `com.google.mlkit.genai.common.FeatureStatus` (0..3) so every decision in
 * this package stays free of the Google artifact and unit-testable on the JVM
 * (#834, DESIGN-D 2).
 */
enum class MlKitFeatureStatus(val sdkValue: Int) {
    UNAVAILABLE(0),
    DOWNLOADABLE(1),
    DOWNLOADING(2),
    AVAILABLE(3),

    /** Unknown/absent SDK value; never treated as available. */
    UNKNOWN(-1),
    ;

    companion object {
        fun fromSdk(value: Int): MlKitFeatureStatus =
            entries.firstOrNull { it.sdkValue == value && it != UNKNOWN } ?: UNKNOWN
    }
}

/**
 * Honest availability mapping for one ML Kit mode (#834, DESIGN-D 2.1/2.2,
 * INTEGRATION 3).
 *
 * Only [MlKitFeatureStatus.AVAILABLE] is available. DOWNLOADABLE and
 * DOWNLOADING are unavailable-with-reason unless the caller explicitly asked
 * for provisioning (a settings action, never mid-call); UNAVAILABLE covers a
 * Play-less device, missing Speech Services by Google / AICore or an
 * unsupported device and must degrade to `onUnavailable`, never crash.
 *
 * No ML Kit API reports which mode actually ran, so ADVANCED evidence is
 * always phrased as `requested=ADVANCED actual=unknown` - the backend never
 * claims Advanced was used.
 */
object MlKitAvailability {

    fun verdict(
        mode: MlKitMode,
        status: MlKitFeatureStatus,
        downloadRequested: Boolean,
        detail: String? = null,
    ): BackendAvailability {
        val suffix = detail?.takeIf { it.isNotBlank() }?.let { " [$it]" } ?: ""
        val modeEvidence =
            "requested=${mode.label} actual=unknown (no ML Kit API reports the mode used)"
        return when (status) {
            MlKitFeatureStatus.AVAILABLE -> BackendAvailability(
                backend = mode.backendId,
                available = true,
                // BASIC has no mode caveat to carry; ADVANCED must carry the
                // honest evidence string even when it is available.
                reason = if (mode == MlKitMode.ADVANCED) "$modeEvidence; checkStatus=AVAILABLE$suffix" else null,
            )

            MlKitFeatureStatus.DOWNLOADABLE -> BackendAvailability(
                backend = mode.backendId,
                available = false,
                reason = "checkStatus=DOWNLOADABLE: model not provisioned" +
                    if (downloadRequested) {
                        " (download requested; provisioning is a settings action)"
                    } else {
                        " (download not requested; provisioning is a settings action)"
                    } + suffix,
            )

            MlKitFeatureStatus.DOWNLOADING -> BackendAvailability(
                backend = mode.backendId,
                available = false,
                reason = "checkStatus=DOWNLOADING: model download in progress$suffix",
            )

            MlKitFeatureStatus.UNAVAILABLE -> BackendAvailability(
                backend = mode.backendId,
                available = false,
                reason = "checkStatus=UNAVAILABLE: Speech Services by Google/AICore " +
                    "missing or device unsupported$suffix",
            )

            MlKitFeatureStatus.UNKNOWN -> BackendAvailability(
                backend = mode.backendId,
                available = false,
                reason = "checkStatus=UNKNOWN$suffix",
            )
        }
    }
}

/** Neutral download status (mirrors `com.google.mlkit.genai.common.DownloadStatus`). */
sealed interface MlKitDownloadStatus {
    data class Started(val bytesToDownload: Long) : MlKitDownloadStatus
    data class Progress(val totalBytesDownloaded: Long) : MlKitDownloadStatus
    data object Completed : MlKitDownloadStatus
    data class Failed(val message: String) : MlKitDownloadStatus
}

/** Provisions the on-device model; implemented over `SpeechRecognizer.download()` in full builds. */
fun interface MlKitModelDownloader {
    fun download(): kotlinx.coroutines.flow.Flow<MlKitDownloadStatus>
}
