package org.evensteven.phone.service

import android.content.Context
import java.io.File
import org.evensteven.phone.service.moonshine.MoonshineModelManifest
import org.evensteven.phone.service.moonshine.MoonshineModelStager

/**
 * Android side of Moonshine model provisioning (#834, DESIGN-B 4): APK assets
 * (bundled only by the opt-in `-PmoonshineModelsDir` staging) or the already
 * staged filesDir copy. The copy/verify/atomic-sentinel logic is the pure
 * [MoonshineModelStager]; this class only supplies the asset opener and the
 * filesDir location.
 *
 * No network path exists here: a model that is neither bundled nor staged is
 * simply unavailable.
 */
internal class MoonshineModelFiles(private val context: Context) {

    private val stager = MoonshineModelStager()

    /** Where the ORT session reads the 8 files from. */
    val modelDir: File =
        File(context.filesDir, "models/moonshine/${MoonshineModelManifest.MODEL_DIR_NAME}")

    /** True when filesDir holds a verified staging (sentinel + recorded sizes). */
    fun isStaged(): Boolean = stager.isStaged(modelDir)

    /** True when this APK bundles all 8 model files as root assets. */
    fun isBundled(): Boolean =
        MoonshineModelManifest.FILES.all { name ->
            runCatching { context.assets.open(name).close() }.isSuccess
        }

    /** Copies bundled assets to [modelDir] with hash verification. */
    fun stage(): MoonshineModelStager.Outcome =
        stager.stage(
            open = { name -> runCatching { context.assets.open(name) }.getOrNull() },
            targetDir = modelDir,
        )
}
