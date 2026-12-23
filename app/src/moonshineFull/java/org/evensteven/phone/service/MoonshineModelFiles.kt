package org.evensteven.phone.service

import android.content.Context
import java.io.File
import org.evensteven.phone.service.CaptionModelPack
import org.evensteven.phone.service.captionmodel.CaptionModelProvisioner
import org.evensteven.phone.service.moonshine.MoonshineModelManifest
import org.evensteven.phone.service.captionmodel.CaptionModelStager

/**
 * Android side of Moonshine model provisioning (#834, DESIGN-B 4): APK assets
 * (bundled only by the opt-in `-PmoonshineModelsDir` staging) or the already
 * staged filesDir copy. The copy/verify/atomic-sentinel logic is the pure
 * [CaptionModelStager]; this class only supplies the asset opener and the
 * filesDir location.
 *
 * No network path exists here: a model that is neither bundled nor staged is
 * unavailable until the user downloads it (CaptionModelProvisioner).
 */
internal class MoonshineModelFiles(private val context: Context) {

    private val stager = CaptionModelStager(MoonshineModelManifest.SHA256)

    /**
     * APK asset path of one model file: the Gradle staging copies the pinned
     * set into `assets/moonshine/<MODEL_DIR_NAME>/` (app/build.gradle.kts),
     * the same layout the F-lane proof test opened. The manifest lists bare
     * file names, so the prefix lives here, once.
     */
    private fun assetPath(name: String): String =
        "moonshine/${MoonshineModelManifest.MODEL_DIR_NAME}/$name"

    /** Where the ORT session reads the 8 files from. */
    val modelDir: File = CaptionModelProvisioner.modelDir(context, CaptionModelPack.MOONSHINE)

    /** True when filesDir holds a verified staging (sentinel + recorded sizes). */
    fun isStaged(): Boolean = stager.isStaged(modelDir)

    /** True when this APK bundles all 8 model files as assets. */
    fun isBundled(): Boolean =
        MoonshineModelManifest.FILES.all { name ->
            runCatching { context.assets.open(assetPath(name)).close() }.isSuccess
        }

    /** Copies bundled assets to [modelDir] with hash verification. */
    fun stage(): CaptionModelStager.Outcome =
        stager.stage(
            open = { name -> runCatching { context.assets.open(assetPath(name)) }.getOrNull() },
            targetDir = modelDir,
        )
}
