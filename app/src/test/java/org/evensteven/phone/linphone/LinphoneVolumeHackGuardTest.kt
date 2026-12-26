package org.evensteven.phone.linphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipFile

/**
 * #831: the shipped Linphone SDK must never adjust the call volume itself.
 *
 * The pinned SDK's `MediastreamerAndroidContext.hackVolumeOnStream` runs
 * `adjustSuggestedStreamVolume` + `adjustStreamVolume` pairs from native
 * soundcard open. On a route switch the pair can land on different devices, so
 * the call volume steps instead of cancelling. The app ships the same SDK AAR
 * repackaged by `linphone-patch/build-linphone-aar.py` with that one method
 * no-op'd (the JNI signature is unchanged); these guards fail if the class that
 * actually ships still references a volume-changing method, if the JNI entry
 * point disappears, or if the build goes back to the upstream artifact.
 */
class LinphoneVolumeHackGuardTest {

    private val classResource = "org/linphone/mediastream/MediastreamerAndroidContext.class"
    private val methodName = "hackVolumeOnStream"
    private val methodDescriptor = "(I)V"
    private val forbiddenMethods =
        setOf("adjustStreamVolume", "adjustSuggestedStreamVolume", "setStreamVolume")

    @Test
    fun shippedSdkDoesNotAdjustStreamVolume() {
        val copies = classLoaderCopies()
        // Engine-free builds carry no Linphone SDK at all; nothing ships there.
        assumeTrue("engine-free build: the Linphone SDK is not on the classpath", copies.isNotEmpty())

        copies.forEach { bytes ->
            val parsed = parse(bytes)
            val offenders = parsed.methodRefs.filter { (owner, name) ->
                owner == "android/media/AudioManager" && name in forbiddenMethods
            }
            assertEquals(
                "the shipped Linphone SDK still adjusts the call volume (see #831): $offenders",
                emptyList<Pair<String, String>>(),
                offenders
            )
            assertTrue(
                "the shipped Linphone SDK lost $methodName$methodDescriptor: the native " +
                    "GetStaticMethodID would fail",
                parsed.methods.contains(methodName to methodDescriptor)
            )
        }
    }

    @Test
    fun classpathCarriesThePatchedAarFromTheBuildTask() {
        val copies = classLoaderCopies()
        assumeTrue("engine-free build: the Linphone SDK is not on the classpath", copies.isNotEmpty())
        val built = File(repoRoot(), "app/build/linphone-patch").listFiles()
            ?.filter { it.name.startsWith("linphone-sdk-android-") && it.name.endsWith("-volume-hack.aar") }
            ?.maxByOrNull { it.lastModified() }
        assumeTrue(
            "patch task output not present (a test-only run that skipped patchLinphoneAar)",
            built != null
        )
        val patchedClass = built!!.let { aar ->
            ZipFile(aar).use { zip ->
                val classesJar = zip.getInputStream(zip.getEntry("classes.jar")).use { it.readBytes() }
                val input = java.util.zip.ZipInputStream(classesJar.inputStream())
                generateSequence { input.nextEntry }
                    .first { it.name == classResource }
                input.readBytes()
            }
        }
        assertTrue(
            "the Linphone class on the test classpath is not the patched AAR class",
            copies.any { it.contentEquals(patchedClass) }
        )
    }

    @Test
    fun buildWiringShipsThePatchedAar() {
        val root = repoRoot()
        val engineBuild = File(root, "engine-linphone/build.gradle.kts").readText()
        val appBuild = File(root, "app/build.gradle.kts").readText()
        assertTrue(
            "engine-linphone must keep declaring the pinned Linphone SDK",
            engineBuild.contains("libs.linphone.sdk")
        )
        assertTrue(
            "the app must exclude the unpatched Linphone SDK artifact",
            appBuild.contains("exclude(group = \"org.linphone\", module = \"linphone-sdk-android\")")
        )
        assertTrue(
            "the app must consume the repackaged AAR built by linphone-patch",
            appBuild.contains("implementation(files(patchLinphoneAar))") &&
                appBuild.contains("linphone-patch/build-linphone-aar.py")
        )
    }

    private fun classLoaderCopies(): List<ByteArray> =
        javaClass.classLoader?.getResources(classResource)?.toList().orEmpty()
            .map { it.openStream().use { stream -> stream.readBytes() } }

    private fun repoRoot(): File =
        generateSequence(File("").absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "settings.gradle.kts").isFile }
            ?: error("repository root not found from ${File("").absoluteFile}")

    private data class Parsed(
        val methodRefs: List<Pair<String, String>>,
        val methods: Set<Pair<String, String>>
    )

    private fun parse(classFile: ByteArray): Parsed {
        val input = DataInputStream(classFile.inputStream())
        assertTrue("not a class file", input.readInt() == 0xCAFEBABE.toInt())
        input.readUnsignedShort() // minor
        input.readUnsignedShort() // major
        val count = input.readUnsignedShort()

        val utf8 = arrayOfNulls<String>(count)
        val classNameIndex = IntArray(count)
        val nameAndType = arrayOfNulls<Pair<Int, Int>>(count)
        val rawRefs = mutableListOf<Pair<Int, Int>>() // (class index, name-and-type index)

        var entry = 1
        while (entry < count) {
            when (val tag = input.readUnsignedByte()) {
                1 -> utf8[entry] = input.readUTF()
                3, 4 -> input.readInt()
                5, 6 -> { input.readLong(); entry++ } // takes two pool entries
                7 -> classNameIndex[entry] = input.readUnsignedShort()
                8, 16, 19, 20 -> input.readUnsignedShort()
                10, 11 -> {
                    val classRef = input.readUnsignedShort()
                    val natRef = input.readUnsignedShort()
                    rawRefs += classRef to natRef
                }
                12 -> {
                    val nameRef = input.readUnsignedShort()
                    val descriptorRef = input.readUnsignedShort()
                    nameAndType[entry] = nameRef to descriptorRef
                }
                9, 17, 18 -> { input.readUnsignedShort(); input.readUnsignedShort() }
                15 -> { input.readUnsignedByte(); input.readUnsignedShort() }
                else -> error("unknown constant pool tag $tag at entry $entry")
            }
            entry++
        }

        input.readUnsignedShort() // access flags
        input.readUnsignedShort() // this class
        input.readUnsignedShort() // super class
        repeat(input.readUnsignedShort()) { input.readUnsignedShort() } // interfaces
        repeat(input.readUnsignedShort()) { skipMember(input) } // fields

        val methods = mutableSetOf<Pair<String, String>>()
        repeat(input.readUnsignedShort()) {
            input.readUnsignedShort() // access flags
            val name = utf8[input.readUnsignedShort()]
            val descriptor = utf8[input.readUnsignedShort()]
            methods += name!! to descriptor!!
            repeat(input.readUnsignedShort()) {
                val attributeName = utf8[input.readUnsignedShort()]
                val length = input.readInt()
                if (name == methodName && descriptor == methodDescriptor && attributeName == "Code") {
                    val code = ByteArray(length)
                    input.readFully(code)
                    assertTrue(
                        "$methodName$methodDescriptor is not a plain no-op: only 'return' is allowed",
                        isReturnOnly(code)
                    )
                } else {
                    input.skipNBytes(length.toLong())
                }
            }
        }

        val methodRefs = rawRefs.map { (classRef, natRef) ->
            val owner = utf8[classNameIndex[classRef]]!!
            val (nameRef, _) = nameAndType[natRef]!!
            owner to utf8[nameRef]!!
        }
        return Parsed(methodRefs, methods)
    }

    /** True when the Code attribute holds exactly one instruction: return. */
    private fun isReturnOnly(code: ByteArray): Boolean {
        val input = DataInputStream(code.inputStream())
        input.readUnsignedShort() // max stack
        input.readUnsignedShort() // max locals
        if (input.readInt() != 1) return false
        return input.readUnsignedByte() == 0xB1 // return
    }

    private fun skipMember(input: DataInputStream) {
        input.readUnsignedShort() // access flags
        input.readUnsignedShort() // name
        input.readUnsignedShort() // descriptor
        skipAttributes(input)
    }

    private fun skipAttributes(input: DataInputStream) {
        repeat(input.readUnsignedShort()) {
            input.readUnsignedShort() // attribute name
            input.skipNBytes(input.readInt().toLong())
        }
    }
}
