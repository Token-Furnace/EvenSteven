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
        assertEquals(682_215_474L, NemotronModelManifest.SIZES.values.sum())
    }

    @Test
    fun `download url is the one verified https base and the notice line is exact`() {
        assertEquals(
            "https://huggingface.co/csukuangfj2/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-1120ms-int8-2026-06-11/resolve/cba1c96ca5ef0e8393b50584ae153a79145dc492",
            NemotronModelManifest.BASE_URL,
        )
        assertEquals(
            "Nemotron 3.5 ASR Streaming 0.6B by NVIDIA Corporation, licensed under the OpenMDW License Agreement 1.1",
            NemotronModelManifest.NOTICE,
        )
    }
}
