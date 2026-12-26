package org.evensteven.phone.service.npucaption

import android.content.Context

/**
 * The consent flow (#834): Agree saves the acceptance record first, then the
 * download starts (licence-B.md section 2: "the app saves the record first,
 * then downloads"). Decline, Back or closing count as no - nothing is saved or
 * downloaded. The existing captions consent stays its own step.
 */
object NpuCaptionConsent {

    fun agreeAndDownload(context: Context, pack: NpuModelPack = NpuCaptionModel.selected()) {
        agreeAndDownload(
            pack = pack,
            record = { NpuCaptionModel.recordAcceptance(context, pack) },
            download = { NpuModelProvisioner.start(context, pack.id) },
        )
    }

    /**
     * The pure ordering the UI relies on: agreement is recorded first,
     * the download starts only after it, never before or instead.
     */
    fun agreeAndDownload(pack: NpuModelPack, record: () -> Unit, download: () -> Unit) {
        record()
        download()
    }

    /**
     * Whether "try again" may go on without asking: only a download the user
     * agreed to, and only while captions are on.
     */
    fun mayResume(captionsOn: Boolean, agreed: Boolean): Boolean = captionsOn && agreed

    fun declined(pack: NpuModelPack) {
        // Nothing is saved or downloaded; the previous engine stays selected.
    }
}
