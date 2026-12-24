package org.evensteven.phone.linphone

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G.729 hardening guard: the shipped decoder must reject RTP payloads
 * whose length is not a whole number of G.729 frames (10-byte frames,
 * optionally followed by one 2-byte SID frame) before decoding.
 *
 * The guard lives in linphone-patch/msbcg729/g729-payload-guard.patch,
 * applied to the pinned upstream g729.c by scripts/build-libmsbcg729.sh
 * at library build time. These checks fail if the patch is dropped from
 * the build, the decoder source changes shape under it, or the shipped
 * jniLibs binaries were built without it.
 */
class G729PayloadGuardTest {

    private fun repoRoot(): File =
        generateSequence(File("").absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "settings.gradle.kts").isFile }
            ?: error("repository root not found from ${File("").absoluteFile}")

    private val guardLiteral = "dropping malformed payload"

    @Test
    fun patchFile_carriesTheLengthGuard() {
        val patch = File(repoRoot(), "linphone-patch/msbcg729/g729-payload-guard.patch")
        assertTrue("guard patch missing: ${patch.path}", patch.isFile)
        val text = patch.readText()
        assertTrue(
            "patch must gate on frame-multiple payload lengths",
            text.contains("(payloadSize % BITSTREAM_FRAME_SIZE) != 0") &&
                text.contains("(payloadSize % BITSTREAM_FRAME_SIZE) != NOISE_BITSTREAM_FRAME_SIZE")
        )
        assertTrue(
            "patch must drop the malformed payload before decoding",
            text.contains(guardLiteral) && text.contains("freemsg(inputMessage)")
        )
        val script = File(repoRoot(), "scripts/build-libmsbcg729.sh").readText()
        assertTrue(
            "build script must apply the guard patch",
            script.contains("g729-payload-guard.patch")
        )
    }

    @Test
    fun shippedBinaries_carryTheGuard() {
        val root = repoRoot()
        for (abi in listOf("arm64-v8a", "armeabi-v7a", "x86_64")) {
            val so = File(root, "app/src/main/jniLibs/$abi/libmsbcg729.so")
            assertTrue("libmsbcg729.so missing for $abi: ${so.path}", so.isFile)
            val bytes = so.readBytes().decodeToString()
            assertTrue(
                "libmsbcg729.so ($abi) was built without the payload-length guard",
                bytes.contains(guardLiteral)
            )
        }
    }
}
