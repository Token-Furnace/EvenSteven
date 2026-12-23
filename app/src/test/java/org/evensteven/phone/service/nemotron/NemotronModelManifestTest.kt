package org.evensteven.phone.service.nemotron

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pinned Nemotron pack (#834): one source for names/sizes/hashes, one download URL. */
class NemotronModelManifestTest {

    @Test
    fun `manifest files, sizes and hashes name the same files everywhere`() {
        val names = NemotronModelFiles.FILES.map { it.name }
        assertEquals(names.toSet(), NemotronModelManifest.FILES.toSet())
        assertEquals(names.toSet(), NemotronModelManifest.SIZES.keys)
        assertEquals(names.toSet(), NemotronModelManifest.SHA256.keys)
        assertEquals(
            listOf(
                NemotronModelFiles.ENCODER,
                NemotronModelFiles.DECODER,
                NemotronModelFiles.JOINER,
                NemotronModelFiles.TOKENS,
            ),
            NemotronModelManifest.FILES,
        )
    }

    @Test
    fun `every size is positive and every hash is a pinned sha256`() {
        NemotronModelManifest.SIZES.values.forEach { assertTrue(it > 0) }
        val sha256 = Regex("^[0-9a-f]{64}$")
        NemotronModelManifest.SHA256.values.forEach { assertTrue(it, sha256.matches(it)) }
    }

    @Test
    fun `total size is the four pinned files`() {
        assertEquals(661_919_397L, NemotronModelManifest.SIZES.values.sum())
    }

    @Test
    fun `download url is the one verified https base and the notice line is exact`() {
        assertEquals(
            "https://huggingface.co/csukuangfj/sherpa-onnx-nemotron-speech-streaming-en-0.6b-int8-2026-01-14/resolve/f13b0c6a48186fdd9fdd8d203b9527b0b709b09f",
            NemotronModelManifest.BASE_URL,
        )
        assertEquals(
            "Licensed by NVIDIA Corporation under the NVIDIA Open Model License",
            NemotronModelManifest.NOTICE,
        )
    }
}
