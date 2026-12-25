import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.type.ArtifactTypeDefinition
import com.android.build.api.variant.FilterConfiguration
import java.io.FileInputStream
import java.security.KeyFactory
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Properties

val enableAbiSplits = providers.gradleProperty("abiSplits")
    .map { it.equals("true", ignoreCase = true) }
    .getOrElse(false)

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// The F-Droid source-only recipe removes the vendored AMR plugin.
val fdroidWithoutAmr = providers.gradleProperty("fdroidWithoutAmr").orNull == "true"

// Issue #25: engine-free build. Presence (like -PshellOnly) selects the
// variant: no SIP engine module, no Linphone SDK, no engine adapter sources.
// The default build never sets it and stays behavior-identical.
val engineFree = providers.gradleProperty("engineFree").isPresent

// Issue #44: opt-in staging of the pinned libbaresip payload for baresip-capable
// lab/proof builds. The default and Play base stay .so-free (AGENTS.md
// modularity; scripts/check_base_modules.py whitelist untouched), and an
// engine-free build never reads it.
val baresipNative = providers.gradleProperty("baresipNative").isPresent

// #834: opt-in staging of the Linphone PCM tap native library
// (app/src/main/cpp). Like baresipNative this is an optional native payload:
// without it the tap is not built and is simply unavailable at runtime
// (fail-closed). The other library there, libevensteven_codecs.so, keeps video
// off the CPU, so every build with the Linphone engine compiles it from source,
// F-Droid included. Only engine-free builds never configure CMake.
val linphoneTapNative = providers.gradleProperty("linphoneTapNative").isPresent
// Issue #834: opt-in ML Kit speech engine (lab/proof builds only). The Google
// genai-speech-recognition AAR and the real PULL backend sources are compiled
// in ONLY when -PmlkitEngine is set (presence semantics, like engineFree /
// baresipNative / moonshineEngine); the default, engineFree and F-Droid builds
// put the stub catalog on the source path (empty backend list) and never
// resolve the AAR. scripts/check_dep_guard.py proves the confinement and
// scripts/check_engine_free.py the stub/full split.
val mlkitEngine = providers.gradleProperty("mlkitEngine").isPresent
if (mlkitEngine && engineFree) {
    throw org.gradle.api.GradleException(
        "-PmlkitEngine is incompatible with -PengineFree: an engine-free build carries no Google deps"
    )
}
if (mlkitEngine && fdroidWithoutAmr) {
    throw org.gradle.api.GradleException(
        "-PmlkitEngine is incompatible with -PfdroidWithoutAmr=true: " +
            "F-Droid builds must not bundle Google ML Kit"
    )
}

val smsRoleProof = providers.gradleProperty("smsRoleProof").orNull == "true"

// Issue #834: Moonshine captions engine, tests only (the published release
// ships the NPU captions switch instead; docs/RELEASING.md no longer passes
// -PmoonshineEngine) and lab builds. The
// moonshine-voice AAR and the real backend sources are compiled in ONLY when
// -PmoonshineEngine is set; the default, engineFree and F-Droid builds use the
// stub catalog (empty backend list) and never resolve the AAR.
// -PmoonshineModelsDir stages the 8 pinned model files as APK assets
// (assets/moonshine/medium-streaming-en/) for lab builds; it requires the engine.
// -PmoonshineEmulatorAbi=x86_64 re-enables x86_64 packaging for emulator runs
// (the proof branch's lab-only ABI change, same gating).
val moonshineEngine = providers.gradleProperty("moonshineEngine").isPresent
val moonshineModelsDir = providers.gradleProperty("moonshineModelsDir").orNull
    ?.trim()?.takeIf { it.isNotEmpty() }
val moonshineEmulatorAbi = providers.gradleProperty("moonshineEmulatorAbi").orNull
    ?.trim()?.takeIf { it.isNotEmpty() } == "x86_64"
if (moonshineEngine && engineFree) {
    throw org.gradle.api.GradleException(
        "-PmoonshineEngine is incompatible with -PengineFree (no SIP engine, no captions engine)"
    )
}
if (moonshineEngine && fdroidWithoutAmr) {
    throw org.gradle.api.GradleException(
        "-PmoonshineEngine is incompatible with -PfdroidWithoutAmr=true: " +
            "F-Droid builds must not bundle the Moonshine AAR"
    )
}
// #834 K23: the tap payloads belong to an engine build; fail fast instead of
// silently dropping the property (mirrors the ML Kit/Moonshine pairs).
if (engineFree && linphoneTapNative) {
    throw org.gradle.api.GradleException(
        "-PlinphoneTapNative is incompatible with -PengineFree: an engine-free build has no tap seam"
    )
}
if (engineFree && baresipNative) {
    throw org.gradle.api.GradleException(
        "-PbaresipNative is incompatible with -PengineFree: an engine-free build has no baresip"
    )
}
if (moonshineModelsDir != null && !moonshineEngine) {
    throw org.gradle.api.GradleException(
        "-PmoonshineModelsDir requires -PmoonshineEngine"
    )
}
if (moonshineEmulatorAbi && !moonshineEngine) {
    throw org.gradle.api.GradleException(
        "-PmoonshineEmulatorAbi requires -PmoonshineEngine"
    )
}
// Issue #834: the pinned model set is staged as assets/moonshine/medium-streaming-en/
// (DESIGN-B 4 asset layout) by a Sync task; only the 8 canonical files are copied,
// so an extra SHA256SUMS or unrelated file in the source dir can never leak into the APK.
val moonshineAssetsDir = layout.buildDirectory.dir("generated/moonshineAssets")
val moonshineAssetFiles = listOf(
    "adapter.ort", "cross_kv.ort", "decoder_kv.ort", "encoder.ort",
    "frontend.model.ort", "frontend.weights.ort", "streaming_config.json", "tokenizer.bin",
)
// K28: gate the whole pinned set, not just streaming_config.json - a missing
// model file must fail here, not as a runtime engine failure.
if (moonshineEngine && moonshineModelsDir != null) {
    val missing = moonshineAssetFiles.filterNot { File(moonshineModelsDir, it).isFile }
    if (missing.isNotEmpty()) {
        throw org.gradle.api.GradleException(
            "-PmoonshineModelsDir '$moonshineModelsDir' is missing ${missing.joinToString()} " +
                "(the 8-file Medium Streaming EN model set)"
        )
    }
}

// Issue #834: Nemotron captions through the NPU service
// (src/nemotronNpu, process :npu). One switch: -PnpuCaptions=/folder. The
// folder holds the pinned QNN-built sherpa AAR (sherpa-qnn.aar, hash pinned
// below) and libs/ with the four Qualcomm runtime libraries; the model is
// not packaged: see NpuModelFiles. The libraries are staged into
// lib/arm64-v8a only and the NPU service is compiled in; without the switch
// no service, no QNN class and no Qualcomm file enter the build. Owner
// rule for this port: the CPU Nemotron engine is never carried - the sherpa
// AAR is refused unless it is the pinned QNN build below, and the NPU
// service has no engine fallback (one :npu retry, then unavailable).
val npuCaptionsRaw = providers.gradleProperty("npuCaptions").orNull
if (npuCaptionsRaw != null && npuCaptionsRaw.isBlank()) {
    throw org.gradle.api.GradleException(
        "-PnpuCaptions requires a folder path (-PnpuCaptions=/folder)"
    )
}
val npuCaptionsFolder = npuCaptionsRaw
    ?.trim()?.takeIf { it.isNotEmpty() }?.let { rootProject.file(it) }
val nemotronNpu = npuCaptionsFolder != null
val sherpaQnnAar = npuCaptionsFolder?.let { File(it, "sherpa-qnn.aar") }
val npuLibsDir = npuCaptionsFolder?.let { File(it, "libs") }
val sherpaQnnAarSha = "ba75f2273ba0fa8716d27c72a49a49d1d300bc8fa95354a7db01d6870cdf1074"
// The two lab flags of the unfinished feature are gone: passing them must
// fail fast instead of silently dropping the switch (K23 pattern).
if (providers.gradleProperty("nemotronSherpaAar").orNull != null ||
    providers.gradleProperty("nemotronNpuLibs").orNull != null
) {
    throw org.gradle.api.GradleException(
        "-PnemotronSherpaAar / -PnemotronNpuLibs are removed: build with -PnpuCaptions=/folder"
    )
}
val nemotronNpuLibShas = linkedMapOf(
    "libQnnHtp.so" to "ebf19c66128da2169176d298b30fcd149d14e2d03f96e629538e26f56b7e2d7d",
    "libQnnSystem.so" to "460e782ff0d4de0ff89e1fbf2f4d8a7f96a0b86203d1de0b6db7413d37bc90af",
    "libQnnHtpV79Skel.so" to "43c87a5df1e970ba3e518b9ee33962036dd111ac9331dea6be154d8ff460ede8",
    "libQnnHtpV79Stub.so" to "21ea3c0d52646332c2312129a90014ed3e6255d198a0109e9c991dd4bacaecf7",
)
// Qualcomm's own notice file for these libraries; it must travel with them.
val qnnNoticeSha = "0c5e8aad3506d0ab881cabaf0dae8de64e1784dc1ee6c873caf24a78fbf01924"
val npuNoticeDir = layout.buildDirectory.dir("generated/npuNotice")
val nemotronNpuJniDir = layout.buildDirectory.dir("generated/nemotronNpuJni")
fun sha256Hex(file: File): String = MessageDigest.getInstance("SHA-256")
    .digest(file.readBytes()).joinToString("") { "%02x".format(it) }
if (nemotronNpu && (engineFree || fdroidWithoutAmr || moonshineEngine)) {
    throw org.gradle.api.GradleException(
        "-PnpuCaptions is incompatible with -PengineFree, -PfdroidWithoutAmr=true " +
            "and -PmoonshineEngine: the NPU captions build carries Qualcomm runtime files"
    )
}
if (nemotronNpu && !linphoneTapNative) {
    throw org.gradle.api.GradleException(
        "-PnpuCaptions requires -PlinphoneTapNative: without the Linphone tap " +
            "native library no call audio reaches any caption engine"
    )
}
// #834 guard: a build without the switch must fail if a Qualcomm runtime
// library is present anywhere in the tree, so a stray copy can never be
// packaged by accident; with the switch a folder in the tree is fine.
if (!nemotronNpu) {
    val stray = rootProject.projectDir.walkTopDown()
        .onEnter { it.name != "build" && it.name != ".git" }
        .filter { it.isFile && it.name.startsWith("libQnn") }
        .toList()
    if (stray.isNotEmpty()) {
        throw org.gradle.api.GradleException(
            "Qualcomm runtime library present without -PnpuCaptions: " +
                stray.joinToString { it.name } +
                " (delete it or build with -PnpuCaptions=/folder)"
        )
    }
}
if (nemotronNpu) {
    // The one accepted AAR is the pinned QNN build: a CPU sherpa AAR in the
    // folder is refused here, so no CPU speech engine can ever be selected.
    val aar = sherpaQnnAar!!
    if (!aar.isFile) {
        throw org.gradle.api.GradleException("-PnpuCaptions '$npuCaptionsFolder' is missing sherpa-qnn.aar")
    }
    if (sha256Hex(aar) != sherpaQnnAarSha) {
        throw org.gradle.api.GradleException(
            "-PnpuCaptions sherpa-qnn.aar is not the pinned QNN sherpa AAR"
        )
    }
    val notice = File(npuCaptionsFolder!!, "NOTICE.txt")
    if (!notice.isFile || sha256Hex(notice) != qnnNoticeSha) {
        throw org.gradle.api.GradleException(
            "-PnpuCaptions '$npuCaptionsFolder' needs Qualcomm's pinned NOTICE.txt"
        )
    }
    val libs = npuLibsDir!!
    if (!libs.isDirectory) {
        throw org.gradle.api.GradleException("-PnpuCaptions '$npuCaptionsFolder' libs/ is not a directory")
    }
    for ((name, expectedSha) in nemotronNpuLibShas) {
        val lib = File(libs, name)
        if (!lib.isFile) {
            throw org.gradle.api.GradleException("-PnpuCaptions '$npuCaptionsFolder/libs' is missing $name")
        }
        if (sha256Hex(lib) != expectedSha) {
            throw org.gradle.api.GradleException("-PnpuCaptions libs/$name is not the pinned library")
        }
    }
}

// Issue #834 R8: the sherpa QNN keep rules apply only when needed - the
// release build adds app/proguard-sherpa-qnn.pro only for -PnpuCaptions builds.
val sherpaQnnProguardFiles = if (nemotronNpu) listOf("proguard-sherpa-qnn.pro") else emptyList()

// Issue #834 packaging: only lib/arm64-v8a may contain libsherpa-onnx-jni.so
// and the libQnn* runtime files. The QNN sherpa AAR also carries armeabi-v7a,
// x86 and x86_64 libraries (an unwanted CPU engine) and libonnxruntime.so;
// keep them out of every APK, universal and 32-bit included.
val npuCaptionsPackagingExcludes = if (nemotronNpu) listOf(
    "lib/armeabi-v7a/libsherpa-onnx-jni.so",
    "lib/armeabi-v7a/libQnn*",
    "lib/x86/libsherpa-onnx-jni.so",
    "lib/x86/libQnn*",
    "lib/x86_64/libsherpa-onnx-jni.so",
    "lib/x86_64/libQnn*",
    "lib/*/libonnxruntime.so",
) else emptyList()

// Non-Play SMS ship builds only (owner decision 2026-12-18, docs/SMS-NONPLAY-RELEASE.md):
// enables the smsRoleProof *release* variant for GitHub/F-Droid-style distribution.
// The Play build never sets either property, so it stays SMS-free by construction.
val smsProofShip = providers.gradleProperty("smsProofShip").orNull == "true"
if (smsProofShip && !smsRoleProof) {
    throw org.gradle.api.GradleException(
        "-PsmsProofShip=true requires -PsmsRoleProof=true (see docs/SMS-NONPLAY-RELEASE.md)"
    )
}

// Issue #23: -PwithoutEmbeddedTailscale=true builds an AAR-less variant:
// the gomobile adapter source set and the tailscale-bridge AAR dependency
// are absent, and the 16K gate does not require libgojni.so. The runtime
// reporting mirror (WITHOUT_EMBEDDED_TAILSCALE BuildConfig) is unchanged.
val withoutEmbeddedTailscale =
    providers.gradleProperty("withoutEmbeddedTailscale").orNull == "true"
val withEmbeddedTailscale = !withoutEmbeddedTailscale

// Remote-control switch (#489, owner decision 2026-12-25 "one single main"):
// -PremoteControl=true builds the lab remote-control feature (real
// LabControl seam, remote sources/strings, :feature-remotecontrol module,
// lab Tailscale bridge library) into ANY build type; it is OFF by default
// for debug and release alike (Play/release/ship builds never set it), and
// the off build carries the no-op LabControl stand-in only — no remote
// class, string, manifest entry, listener or key. Exactly one tree is on
// the source path, chosen here at configuration time (absent-not-excluded
// moonshine idiom below); this is a build-time property, not a runtime
// boolean. Lab builds pass -PremoteControl=true (es-ship flag). Parsing
// mirrors -PgooglePush: absent/=false = OFF, bare/=true (any case) = ON,
// anything else is rejected.
val remoteControlRaw = providers.gradleProperty("remoteControl").orNull
val remoteControl = when {
    remoteControlRaw == null -> false
    remoteControlRaw.isEmpty() -> true
    remoteControlRaw.equals("true", ignoreCase = true) -> true
    remoteControlRaw.equals("false", ignoreCase = true) -> false
    else -> throw org.gradle.api.GradleException(
        "Invalid -PremoteControl value '$remoteControlRaw': use bare -PremoteControl, -PremoteControl=true or -PremoteControl=false"
    )
}
if (remoteControl && smsProofShip) {
    // A switch-on release candidate must never be publishable: the SMS
    // ship build is a distribution artifact, so the combination is refused
    // at configuration time (release/Play jobs additionally prove absence
    // with scripts/check_no_remote_control.py on every release artifact).
    throw org.gradle.api.GradleException(
        "-PremoteControl=true is incompatible with -PsmsProofShip=true: " +
            "a remote-control build must not be a ship candidate"
    )
}
if (remoteControl && !withEmbeddedTailscale) {
    // The switch-on tailnet relay extension resolves org.evensteven.tsbridge
    // from the bridge AAR, which AAR-less builds (#23) never put on the
    // classpath. Fail closed instead of a broken switch-on compile.
    throw org.gradle.api.GradleException(
        "-PremoteControl=true is incompatible with -PwithoutEmbeddedTailscale=true: " +
            "the switch-on tailnet relay needs the bridge AAR"
    )
}

// Optional Google (FCM) push transport switch (#708): value semantics,
// identical parsing in settings.gradle.kts (pinned by
// scripts/test_feature_flags.py). Absent or =false = OFF, so the
// free/default build has no com.google.firebase / com.google.android.gms
// artifact (scripts/check_dep_guard.py proves it); bare -PgooglePush
// (empty value) and =true = ON (any case, ignoreCase = true; documented
// bare opt-in preserved); =false = OFF same as absent; any other value
// is rejected. settings.gradle.kts additionally rejects the
// fdroidWithoutAmr=true + Google-ON combination before configuring.
val googlePushRaw = providers.gradleProperty("googlePush").orNull
val googlePush = when {
    googlePushRaw == null -> false
    googlePushRaw.isEmpty() -> true
    googlePushRaw.equals("true", ignoreCase = true) -> true
    googlePushRaw.equals("false", ignoreCase = true) -> false
    else -> throw org.gradle.api.GradleException(
        "Invalid -PgooglePush value '$googlePushRaw': use bare -PgooglePush, -PgooglePush=true or -PgooglePush=false"
    )
}

// APK splits and the pre-build check must agree on the ABIs we ship.
// Issue #834: a Moonshine emulator build ships x86_64 only (lab/proof builds;
// the same ABI change the Moonshine proof branch ran). Default builds keep the
// phone ABIs.
val shippedAbis = if (moonshineEngine && moonshineEmulatorAbi) {
    listOf("x86_64")
} else {
    listOf("arm64-v8a", "armeabi-v7a")
}

// Build commit identity (fresh-1 ask): versionName carries the source
// commit so installed builds can name what they are (es-ship fresh
// reads it via dumpsys for its BUILD line). Values come from git at
// configuration time via providers.exec, overridable with
// -PbuildSha= / -PbuildCommitTime= (epoch seconds) for trees without
// .git (es-ship builder copies, F-Droid). No .git and no property =
// empty fields and no suffix — the build must never fail for this.
// COMMIT time (not build time) keeps the build reproducible.
val buildShaOverride = providers.gradleProperty("buildSha").orNull?.trim()
    ?.takeIf { it.matches(Regex("[0-9a-f]{40}")) }
val buildCommitTimeOverride =
    providers.gradleProperty("buildCommitTime").orNull?.takeIf { it.isNotBlank() }
fun gitExecText(vararg args: String): String? = runCatching {
    providers.exec {
        commandLine(*args)
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim().ifBlank { null }
}.getOrNull()
// Git identity is trusted only when the discovered top-level IS this
// build's root: a .git-less copy nested inside an unrelated repo
// (es-ship sandbox, unpacked archive in a managed workspace) must
// not inherit the enclosing repo's SHA/time/dirty state.
val gitIdentityAvailable: Boolean = runCatching {
    val topLevel = gitExecText("git", "rev-parse", "--show-toplevel")
    topLevel != null &&
        File(topLevel).canonicalFile == rootProject.projectDir.canonicalFile
}.getOrDefault(false)
val buildGitSha: String? = buildShaOverride
    ?: if (gitIdentityAvailable) {
        gitExecText("git", "rev-parse", "HEAD")?.takeIf { it.matches(Regex("[0-9a-f]{40}")) }
    } else {
        null
    }
val buildGitCommitEpoch: Long? = buildCommitTimeOverride?.toLongOrNull()
    ?: if (gitIdentityAvailable) {
        gitExecText("git", "show", "-s", "--format=%ct", "HEAD")?.toLongOrNull()
    } else {
        null
    }
val buildGitDirty: Boolean = gitIdentityAvailable &&
    !gitExecText("git", "status", "--porcelain").isNullOrEmpty()
// -PversionSuffix=off opts out of the commit suffix entirely
// (tagged-release and F-Droid-recipe builds that must match their
// declared version exactly); BuildConfig fields stay populated.
val versionSuffixEnabled =
    !providers.gradleProperty("versionSuffix").orNull.equals("off", ignoreCase = true)
val buildCommitSuffix: String = if (buildGitSha != null) {
    val timePart = buildGitCommitEpoch?.let { epoch ->
        // Absurd overrides degrade to no time part, never a crash.
        runCatching {
            "." + DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmm'Z'")
                .withZone(ZoneOffset.UTC)
                .format(Instant.ofEpochSecond(epoch))
        }.getOrNull()
    } ?: ""
    val dirtyPart = if (buildGitDirty) "-dirty" else ""
    "+g${buildGitSha.take(9)}$timePart$dirtyPart"
} else {
    ""
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        load(FileInputStream(keystorePropertiesFile))
    }
}

android {
    namespace = "org.evensteven.phone"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.evensteven.phone"
        minSdk = 26
        targetSdk = 36
        versionCode = 12
        // Literal on purpose: repo text tooling (fdroid_checks, release
        // tag gates, release-evidence) parses this line. The commit
        // suffix rides versionNameSuffix instead (below), so the
        // installed APK versionName carries it without breaking the
        // parsers. -PversionSuffix=off opts out (tagged-release and
        // F-Droid-recipe builds that must match their declared
        // version exactly); BuildConfig GIT_SHA/GIT_COMMIT_TIME are
        // still populated either way.
        versionName = "1.1.9-dev"
        if (versionSuffixEnabled) {
            versionNameSuffix = buildCommitSuffix
        }
        // Runtime capability flags (issue #24 F2): BuildConfig mirrors of the
        // Gradle vals above, so -PfdroidWithoutAmr=true / -PsmsRoleProof=true
        // builds differ at runtime, not only at build time. Boolean fields.
        buildConfigField("boolean", "FDROID_WITHOUT_AMR", fdroidWithoutAmr.toString())
        // Issue #25: runtime capability mirror of -PengineFree (presence).
        buildConfigField("boolean", "ENGINE_FREE", engineFree.toString())
        buildConfigField("boolean", "SMS_ROLE_PROOF", smsRoleProof.toString())
        buildConfigField("boolean", "WITHOUT_EMBEDDED_TAILSCALE", withoutEmbeddedTailscale.toString())
        buildConfigField("boolean", "GOOGLE_PUSH", googlePush.toString())
        // Issue #834: runtime mirror of -PmlkitEngine (presence).
        buildConfigField("boolean", "MLKIT_ENGINE", mlkitEngine.toString())
        // Mirrors -PversionSuffix=off so tests can skip suffix-carry
        // assertions on opt-out (exact-match release/F-Droid) builds.
        buildConfigField("boolean", "VERSION_SUFFIX_ENABLED", versionSuffixEnabled.toString())
        // Build commit identity (fresh-1): full SHA + commit epoch
        // seconds ("" when unknown — no-.git/no-override builds).
        buildConfigField("String", "GIT_SHA", "\"${buildGitSha ?: ""}\"")
        buildConfigField("String", "GIT_COMMIT_TIME", "\"${buildGitCommitEpoch?.toString() ?: ""}\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        if (!enableAbiSplits) {
            ndk {
                abiFilters += shippedAbis
            }
        }
        if (!engineFree) {
            externalNativeBuild {
                cmake {
                    // Follow shippedAbis, including the debug x86_64 overlay
                    // that rewrites the shippedAbis literal on the builder.
                    abiFilters += shippedAbis
                    // Pure C sources: no STL is linked, so AGP does not add a
                    // second libc++_shared.so next to the AAR's copy.
                    arguments += "-DANDROID_STL=none"
                    arguments += "-DEVENSTEVEN_TAP=${if (linphoneTapNative) "ON" else "OFF"}"
                }
            }
        }
    }

    if (enableAbiSplits) {
        splits {
            abi {
                isEnable = true
                reset()
                include(*shippedAbis.toTypedArray())
                isUniversalApk = true
            }
        }
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            enableUnitTestCoverage = true
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
                *sherpaQnnProguardFiles.toTypedArray()
            )
            signingConfig = if (keystorePropertiesFile.exists()) {
                signingConfigs.getByName("release")
            } else {
                null
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testCoverage {
        jacocoVersion = libs.versions.jacoco.get()
    }

    sourceSets {
        getByName("main") {
            if (!engineFree) {
                // Issue #25: engine adapters live in a separate source tree.
                // Added only for engine builds: Kotlin source sets do not
                // reliably honor AndroidSourceDirectorySet excludes, so an
                // engine-free build must never see these files at all.
                java.srcDir("src/engineFull/java")
                resources.srcDir("src/engineFull/resources")
            }
            if (!engineFree && baresipNative) {
                // Issue #44: scripts/build-baresip.sh output (gitignored,
                // never committed - .gitignore:19) is otherwise consumed by
                // nothing: :engine-baresip is a java-library, so AGP never
                // sees its jniLibs. Opt-in only: the default base APK/AAB
                // must stay .so-free (AGENTS.md, #44 dep-guard).
                jniLibs.srcDir("../engine-baresip/src/main/jniLibs")
            }
            // Issue #834: exactly one Moonshine catalog is on the source path.
            // Full: real PUSH backend (imports ai.moonshine.*, AAR present).
            // Stub: same function, empty list, no AAR import - so the default
            // and engineFree builds compile and stay byte-identical.
            if (moonshineEngine) {
                java.srcDir("src/moonshineFull/java")
                // MIT and friends: the notices travel with the engine.
                assets.srcDir("src/moonshineFull/assets")
                if (moonshineModelsDir != null) {
                    assets.srcDir(moonshineAssetsDir)
                }
            } else {
                java.srcDir("src/moonshineStub/java")
            }
            // Issue #834: exactly one ML Kit catalog is on the source path.
            // Full: real PULL backend over the ML Kit AAR. Stub: same
            // functions, empty list, no Google import - so the default and
            // engineFree builds compile and stay behavior-identical.
            if (mlkitEngine) {
                java.srcDir("src/mlkitFull/java")
            } else {
                java.srcDir("src/mlkitStub/java")
            }
            // Issue #834: exactly one NemotronBackends catalog is on the
            // source path. NPU builds get the :npu service client/engine
            // from src/nemotronNpu and stage the four Qualcomm libraries
            // for arm64-v8a only; every other build gets the empty stub.
            // There is deliberately no CPU catalog.
            if (nemotronNpu) {
                java.srcDir("src/nemotronNpu/java")
                jniLibs.srcDir(nemotronNpuJniDir)
                assets.srcDir(npuNoticeDir)
            } else {
                java.srcDir("src/nemotronStub/java")
            }
            if (withEmbeddedTailscale) {
                // Issue #23: gomobile bridge adapter in its own tree, present
                // only in AAR builds (same absent-not-excluded rule as above):
                // an AAR-less build must never see gomobile types at all.
                java.srcDir("src/withTailscale/java")
                resources.srcDir("src/withTailscale/resources")
            }
            // Remote control (#489): exactly one LabControl tree is on the
            // source path, chosen by -PremoteControl at configuration time.
            // On: real seam + remote sources/strings (any build type).
            // Off (default): the no-op stand-in only, so off builds contain
            // no remote-control class, string, listener or key at all.
            if (remoteControl) {
                java.srcDir("src/remoteControlOn/java")
                res.srcDir("src/remoteControlOn/res")
            } else {
                java.srcDir("src/remoteControlOff/java")
            }
        }
        getByName("test") {
            if (!engineFree) {
                // Engine-specific host tests live with the engine sources;
                // an engine-free build has neither the classes nor modules
                // they compile against.
                java.srcDir("src/engineFullTest/java")
            }
            // Issue #834: ML Kit unit tests import the engine classes, so
            // they exist only in builds that carry them.
            if (mlkitEngine) {
                java.srcDir("src/testMlkit/java")
            }
            // Issue #834: the NPU retry-policy, support-check and
            // model-file tests import classes that exist only in
            // -PnpuCaptions builds.
            if (nemotronNpu) {
                java.srcDir("src/testNemotronNpu/java")
            }
            // Remote-control unit tests import the switch-on classes, so
            // they exist only in builds that carry them; the off pin tests
            // exist only in default (switch-off) builds.
            if (remoteControl) {
                java.srcDir("src/remoteControlOnTest/java")
            } else {
                java.srcDir("src/remoteControlOffTest/java")
            }
        }
        getByName("androidTest") {
            // Issue #834: the ML Kit instrumented tests import the AAR.
            if (mlkitEngine) {
                java.srcDir("src/androidTestMlkit/java")
            }
        }
        getByName("androidTest") {
            // Issue #834: the Moonshine instrumented tests import the AAR, so
            // they exist only in builds that carry it.
            if (moonshineEngine) {
                java.srcDir("src/androidTestMoonshine/java")
                assets.srcDir("src/androidTestMoonshine/assets")
            }
        }
        getByName("androidTest") {
            // Remote-control instrumented tests import the switch-on
            // classes, so they exist only in switch-on builds.
            if (remoteControl) {
                java.srcDir("src/androidTestRemoteControlOn/java")
            }
        }
    }

    if (!engineFree) {
        // #834: the only Gradle-built native module: the video codec guard, and
        // with -PlinphoneTapNative also the PCM tap.
        // The NDK comes from the environment both on the builder (es-ship
        // sources the versioned SDK) and in CI (ANDROID_NDK_HOME is exported
        // for the Go bridge). ndkPath and ndkVersion must agree, so the
        // version is read from the NDK's own source.properties.
        val ndkHome = System.getenv("ANDROID_NDK_HOME")
        if (!ndkHome.isNullOrBlank()) {
            ndkPath = ndkHome
            val revision = file("$ndkHome/source.properties")
                .takeIf { it.isFile }
                ?.readLines()
                ?.firstOrNull { it.startsWith("Pkg.Revision") }
                ?.substringAfter("=")
                ?.trim()
            if (!revision.isNullOrBlank()) ndkVersion = revision
        }
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                // The versioned builder SDK ships CMake 3.31.6.
                version = "3.31.6"
            }
        }
    }

    lint {
        checkReleaseBuilds = true
        // Compose BOM 2026.06.01 (compose-ui 1.11.4) adds two vendor checks that
        // flag pre-existing call sites: the lintRelease report lists 12 errors in
        // 8 shared UI files - 1 NonObservableLocale (RecentsTab) and 11
        // LocalContextGetResourceValueCall (ContactCardSheet 2,
        // LinesAndSettingsSheet 2, MainActivity 1, MessagesTab 2,
        // RecentsCallCardSheet 2, SettingsAccountDialogs 1,
        // SettingsAppearanceSections 1). Fixing them means editing those 8 files,
        // which the 26 open PRs also touch, so this toolchain-only PR keeps them
        // out and records the debt for a follow-up (details on #851).
        disable += setOf("NonObservableLocale", "LocalContextGetResourceValueCall")
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    if (smsRoleProof) {
        flavorDimensions += "smsRoleScope"
        productFlavors {
            create("smsRoleProof") {
                dimension = "smsRoleScope"
                // Owner rule (2026-12-18): one EvenSteven app per phone. Debug
                // proof builds keep the .smsroleproof suffix (never installed
                // next to the main app); SHIP builds install as the main
                // package org.evensteven.phone (docs/SMS-NONPLAY-RELEASE.md).
                applicationIdSuffix = if (smsProofShip) "" else ".smsroleproof"
                // AGP concatenates defaultConfig.versionNameSuffix (the
                // commit suffix above) THEN this flavor suffix, giving
                // 1.1.9-dev+g<sha>.<time>-smsproof (badging-verified).
                versionNameSuffix = "-smsproof"
            }
        }
    }

    androidResources {
        // Strip unused ~8.5 MB of Linphone sample tracks & MKV ringtones while keeping rootca.pem, grammars, and tones
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~:dont_wait_too_long.mkv:its_a_game.mkv:soft_as_snow.mkv:house_keeping.mkv:four_hands_together.mkv:notes_of_the_optimistic.mkv:leaving_dreams.mkv:toy-mono.wav:hello16000.wav:hello8000.wav"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            // Issue #834: emulator builds keep x86_64 packaged (the proof
            // branch's lab-only change, same gating); every other build
            // excludes both 32-bit x86 and x86_64 as before.
            excludes += if (moonshineEngine && moonshineEmulatorAbi) {
                listOf("lib/x86/**")
            } else {
                listOf("lib/x86/**", "lib/x86_64/**")
            }
            // #1091: the CMake link stand-in for libmediastreamer2.so is named
            // libmediastreamer2_linkstub.so so it can never shadow the real
            // AAR library; AGP still stages it with the other CMake outputs,
            // so exclude exactly that name from every ABI.
            excludes += listOf("lib/*/libmediastreamer2_linkstub.so")
            // Issue #834: the CPU-engine and libonnxruntime libraries of the
            // QNN sherpa AAR stay out of every APK (see npuCaptionsPackagingExcludes).
            excludes += npuCaptionsPackagingExcludes
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            // Issue #25: each engine source registers its provider in the
            // same ServiceLoader file; merge the entries instead of failing
            // on (or silently keeping only one) duplicate resource paths.
            merges += "META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider"
            merges += "META-INF/services/org.evensteven.feature.TailnetBridgeProvider"
        }
    }
}

if (enableAbiSplits) {
    val abiCodes = mapOf(
        "armeabi-v7a" to 1,
        "arm64-v8a" to 2
    ) + if (moonshineEngine && moonshineEmulatorAbi) mapOf("x86_64" to 4) else emptyMap()
    androidComponents {
        onVariants { variant ->
            val baseCode = android.defaultConfig.versionCode ?: 12
            variant.outputs.forEach { output ->
                val abiFilter = output.filters
                    .find { it.filterType == FilterConfiguration.FilterType.ABI }
                    ?.identifier
                val abiOffset = if (abiFilter != null) abiCodes[abiFilter] ?: 0 else 0
                // Non-Play SMS ship builds reserve +5 (docs/RELEASING.md §1):
                // any SMS artifact must upgrade any standard artifact of the
                // same version on a phone (one-app rule), so ship codes are
                // B*10+5/+6/+7 instead of the standard B*10+0/+1/+2.
                val shipOffset = if (smsProofShip) 5 else 0
                output.versionCode.set(baseCode * 10 + abiOffset + shipOffset)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// #831: Linphone SDK volume-hack no-op.
//
// The pinned prebuilt AAR (org.linphone:linphone-sdk-android, declared by
// :engine-linphone) runs adjustSuggestedStreamVolume + adjustStreamVolume
// pairs from native soundcard open. On a route switch the pair can land on
// different devices and step the call volume instead of cancelling it.
// linphone-patch/ carries that one Java method with a no-op body and a script
// that repackages the upstream AAR deterministically (native libraries stay
// byte-identical). :app excludes the unpatched artifact from :engine-linphone
// and puts the repackaged AAR on the classpath instead.
// ---------------------------------------------------------------------------
val linphoneUpstream: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
    description = "Pinned upstream Linphone SDK AAR, input of patchLinphoneAar (#831)"
}
dependencies {
    // Literal coordinate, not the version-catalog SDK alias: the engine-free
    // guard check (scripts/check_engine_free.py) owns the rule that :app never
    // declares it; this configuration only locates the upstream AAR to patch.
    linphoneUpstream("org.linphone:linphone-sdk-android:${libs.versions.linphone.get()}")
}

val linphonePatchedAar = layout.buildDirectory.file(
    "linphone-patch/linphone-sdk-android-${libs.versions.linphone.get()}-volume-hack.aar"
)
// android.jar of the compile SDK: the patched Java source is compiled against
// the SDK classes plus the platform classes it still references.
val androidJarForPatch = providers.provider {
    android.sdkDirectory.resolve("platforms/android-${android.compileSdk}/android.jar")
}
val patchLinphoneAar = tasks.register<org.gradle.api.tasks.Exec>("patchLinphoneAar") {
    group = "build"
    description = "#831: repackage the Linphone SDK AAR with the volume-hack no-op"
    inputs.files(linphoneUpstream)
    inputs.file(rootProject.layout.projectDirectory.file("linphone-patch/build-linphone-aar.py"))
    inputs.file(rootProject.layout.projectDirectory.file("linphone-patch/MediastreamerAndroidContext.java"))
    inputs.file(rootProject.layout.projectDirectory.file("linphone-patch/BuildConfig.java"))
    inputs.file(androidJarForPatch)
    // The class bytes come from the daemon's javac; a different JDK is a
    // different input even when the AAR and the source are unchanged.
    inputs.property("jdkVersion", providers.systemProperty("java.version"))
    outputs.file(linphonePatchedAar)
    doFirst {
        commandLine(
            "python3",
            rootProject.file("linphone-patch/build-linphone-aar.py").absolutePath,
            "--upstream", linphoneUpstream.singleFile.absolutePath,
            "--android-jar", androidJarForPatch.get().absolutePath,
            "--output", linphonePatchedAar.get().asFile.absolutePath,
        )
    }
}

dependencies {
    implementation(project(":core-model"))
    implementation(project(":core-routing"))
    implementation(project(":core-messaging"))
    implementation(project(":feature-push"))
    implementation(project(":feature-push-android"))
    if (googlePush) {
        // Optional Google push transport: the module is in the build only
        // when the switch is ON (bare/empty or =true; settings.gradle.kts),
        // and this line is only evaluated then, so the free build (absent
        // or =false) can never resolve it. Invalid values are rejected at
        // configuration before this block runs.
        implementation(project(":feature-push-google"))
    }
    implementation(project(":data"))
    // #851 event-log foundation: encrypted Room/SQLCipher storage shared by
    // every lane. Foundation only in this slice - no producer is wired yet.
    implementation(project(":eventlog"))
    // #851 step 3 (store A): call history opens its own SQLCipher database
    // through the same key-management mechanism the :eventlog foundation
    // provides; the native core comes from this one dependency.
    implementation(libs.sqlcipher.android)
    // sqlcipher-android declares androidx.sqlite at runtime scope only; its
    // SQLiteOpenHelper/SQLiteDatabase implement those supertypes, so the
    // compile classpath needs it explicitly (2.7.0 = what Room 2.8.5 uses).
    implementation(libs.androidx.sqlite)
    implementation(project(":telecom-sim"))
    implementation(project(":feature-api"))
    // Remote-control wire classes (#489), split out of :feature-api: on the
    // classpath only in switch-on builds (-PremoteControl=true), in any
    // build type; switch-off builds never resolve the module, so the jar
    // cannot be packaged (docs/REMOTE-CONTROL.md). The remoteControlOn
    // sources are the only consumers; main never references these classes
    // (neutral LabControl seam instead).
    if (remoteControl) {
        implementation(project(":feature-remotecontrol"))
    }
    implementation(project(":screening-core"))
    implementation(project(":sip-api"))
    if (!engineFree) {
        implementation(project(":engine-baresip"))
        // #831: :engine-linphone declares the pinned SDK as api(); exclude the
        // unpatched artifact here and ship the repackaged AAR (patchLinphoneAar)
        // instead, so no build can end up with both copies on the classpath.
        implementation(project(":engine-linphone")) {
            exclude(group = "org.linphone", module = "linphone-sdk-android")
        }
        implementation(files(patchLinphoneAar))
    }
    implementation(project(":shell-ui"))
    implementation(project(":ui"))
    if (smsRoleProof) {
        add("smsRoleProofImplementation", project(":sms-inbound"))
        add("smsRoleProofImplementation", project(":sms-persistence"))
        add("smsRoleProofImplementation", project(":sms-provider"))
    }
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.zxing.embedded) // QR scanner, Apache-2.0, decodes on the device
    // Two builds of one bridge (scripts/build-tailscale-bridge.sh). Switch-on
    // builds get the lab one (with the remote-control listener behind the
    // `remotecontrol` Go tag); without that file a switch-on build falls
    // back to the standard one and only the tailnet leg of remote control
    // is missing (docs/REMOTE-CONTROL.md). Switch-off builds always get the
    // standard one, without the listener. Absent entirely in AAR-less
    // builds (#23, withEmbeddedTailscale).
    if (withEmbeddedTailscale) {
        if (remoteControl) {
            implementation(files(
                if (file("libs/tailscale-bridge-lab.aar").exists()) "libs/tailscale-bridge-lab.aar"
                else "libs/tailscale-bridge.aar"
            ))
        } else {
            implementation(files("libs/tailscale-bridge.aar"))
        }
    }
    if (moonshineEngine) {
        androidTestImplementation("ai.moonshine:moonshine-voice:0.1.6")
        // Issue #834: Moonshine Voice Android binding (MIT), vendored CPU-only
        // ONNX Runtime. Release and lab builds that pass -PmoonshineEngine; the
        // default, engineFree and F-Droid builds never resolve it (the stub
        // catalog has no import). Its downloader, background worker and
        // microphone screen are unused, so their libraries stay out.
        implementation("ai.moonshine:moonshine-voice:0.1.6") {
            exclude(group = "com.squareup.okhttp3", module = "okhttp")
            exclude(group = "androidx.work", module = "work-runtime")
            exclude(group = "androidx.appcompat", module = "appcompat")
            exclude(group = "com.google.android.material", module = "material")
        }
    }
    if (mlkitEngine) {
        // Issue #834: ML Kit GenAI speech recognition (Basic + Advanced share
        // this one BETA artifact). Only this guarded block may name it; the
        // default/engineFree/F-Droid builds never resolve it.
        implementation(libs.mlkit.genai.speech.recognition)
        androidTestImplementation(libs.mlkit.genai.speech.recognition)
    }
    if (nemotronNpu) {
        // Issue #834: the pinned QNN-built sherpa-onnx AAR (hash checked
        // above). Only -PnpuCaptions builds resolve it and only the pinned
        // QNN build is accepted, so no CPU engine payload can enter.
        implementation(files(sherpaQnnAar!!))
    }
    testImplementation(libs.junit)
    testImplementation(libs.sqlite.jdbc)
    testImplementation("org.json:json:20240303")
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}

androidComponents.beforeVariants { variant ->
    if (smsRoleProof && !smsProofShip && variant.buildType != "debug") {
        variant.enable = false
    }
    // #834: release variants exist with -PnpuCaptions (the release task
    // refusal of the lab-only flag is gone); only the SMS proof flavor
    // keeps its debug-only release gate above.
}

// ---------------------------------------------------------------------------
// 16 KiB early gate (see ALIGN16K.md).
//
// For every variant, a verification task is registered through the AGP
// variant API and wired into that variant's preBuild lifecycle task, so it
// runs *before* compilation. It grades every prebuilt native library AGP has
// already resolved for the variant (runtimeConfiguration: local file deps
// such as libs/tailscale-bridge.aar plus all transitive AARs, opened as
// zips) together with the variant's jniLibs source directories, for each
// shipped 64-bit ABI (ABI-filtered variant outputs when splits/filters are
// declared; otherwise every 64-bit ABI present -- strictly fail-closed).
//
// Boundary: libraries *generated during* the build (externalNativeBuild
// outputs, custom transforms that synthesise .so files) do not exist before
// compilation and cannot be inspected here; the #834 codec guard and Linphone
// tap libraries are such outputs. Those stay covered by the final
// APK gate (scripts/verify-16k-apk.py) wired as a required job in
// .github/workflows/android-ci.yml.
// ---------------------------------------------------------------------------
androidComponents.onVariants { variant ->
    if (engineFree) {
        // Issue #25: no SIP engine means no VoIP ConnectionService may be
        // exported. The overlay replaces the main-manifest component with a
        // disabled one (never removes unrelated Telecom services).
        variant.sources.manifests.addStaticManifestFile("src/engineFree/AndroidManifest.xml")
    }
    if (nemotronNpu) {
        // Issue #834: only -PnpuCaptions builds merge the :npu
        // service declaration; every other build has no such service.
        variant.sources.manifests.addStaticManifestFile("src/nemotronNpu/AndroidManifest.xml")
    }
    val variantLabel = variant.name.replaceFirstChar { it.uppercase() }
    // Project dependencies expose many variant artifacts. Request their JNI
    // directories explicitly and keep all external archives in their original form.
    val runtime = variant.runtimeConfiguration.incoming
    val archives = runtime.artifactView {
        componentFilter { it !is ProjectComponentIdentifier }
    }.files
    val projectJni = runtime.artifactView {
        componentFilter { it is ProjectComponentIdentifier }
        attributes.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "android-jni")
    }.files
    val nativeInputs = archives + projectJni
    val verifyTask = tasks.register<Exec>("verify${variantLabel}16kNativeInputs") {
        description = "Fail before compilation if any resolved prebuilt native " +
            "library for a shipped 64-bit ABI is not 16 KiB aligned."
        group = "verification"
        val checkerScript = rootProject.file("scripts/check-16k-native-inputs.py")
        val verifierScript = rootProject.file("scripts/verify-16k-apk.py")
        inputs.property("abis", shippedAbis)
        inputs.property("fdroidWithoutAmr", fdroidWithoutAmr)
        inputs.property("withoutEmbeddedTailscale", withoutEmbeddedTailscale)
        inputs.files(nativeInputs)
        inputs.files(checkerScript, verifierScript)
        inputs.files(variant.sources.jniLibs!!.all)
        doFirst {
            val jniLibDirs = variant.sources.jniLibs!!.all.get().flatten()
                .map { it.asFile }.filter { it.exists() }
            val command = mutableListOf("python3", checkerScript.absolutePath)
            val shipped64 = shippedAbis.filter { it == "arm64-v8a" || it == "x86_64" }
            command += listOf("--abi", shipped64.joinToString(","))
            if (withEmbeddedTailscale) {
                command += listOf("--require-lib", "libgojni.so")
            } else {
                command += listOf("--forbid-lib", "libgojni.so")
            }
            // libsqlcipher.so is BASE in every variant (check_base_modules.py) — require it like libgojni.
            command += listOf("--require-lib", "libsqlcipher.so")
            if (!fdroidWithoutAmr && "arm64-v8a" in shipped64) {
                command += listOf("--require-lib", "arm64-v8a/libmsamr.so")
            }
            // Issue #5: every engine build ships liblinphone.so; engine-free
            // drops Linphone by design, so require it only for engine builds.
            // The ABI-qualified name keeps a lab-only x86_64 ABI from
            // demanding an arm64 library.
            if (!engineFree && "arm64-v8a" in shipped64) {
                command += listOf("--require-lib", "arm64-v8a/liblinphone.so")
            }
            // G.729 plugin (linphone-patch/README.md). The F-Droid recipe deletes
            // the prebuilt file and builds the codec into the SDK instead.
            if (!engineFree && !fdroidWithoutAmr) {
                shipped64.forEach { command += listOf("--require-lib", "$it/libmsbcg729.so") }
            }
            command += nativeInputs.files.map { it.absolutePath }
            command += jniLibDirs.map { it.absolutePath }
            commandLine(command)
        }
    }
    variant.lifecycleTasks.registerPreBuild(verifyTask)
}

// ---------------------------------------------------------------------------
// #1091 stand-in stub gate on the packaged native libraries (final APK).
//
// The preBuild gate above inspects *resolved inputs* before compilation, so a
// stand-in .so that AGP picks up while packaging (the empty CMake
// libmediastreamer2.so stand-in, 1616 bytes, shipped instead of the real
// 7.8 MiB Linphone AAR library) is only visible afterwards. Every assemble
// of the app module therefore re-runs scripts/check_base_modules.py over the
// APKs it just produced; that check already fails the build on unexpected or
// duplicate base libraries, and now also on a packaged .so that is a tiny
// stand-in instead of the real library. Opt-in payload builds whose native
// libraries the base allowlist does not cover yet (Moonshine, tap, baresip,
// MLKit staging) skip the gate until their payloads are allowlisted.
// ---------------------------------------------------------------------------
val baseModulesCheck = tasks.register<Exec>("checkPackagedBaseModules") {
    description = "Fail the build when a packaged native library is a stand-in stub (#1091)."
    group = "verification"
    val checkerScript = rootProject.file("scripts/check_base_modules.py")
    inputs.files(checkerScript)
    doFirst {
        val skipPayload = moonshineEngine || linphoneTapNative || baresipNative || mlkitEngine || nemotronNpu
        val apks = fileTree(buildDir.resolve("outputs/apk")) {
            include("**/*.apk")
            exclude("**/*androidTest*")
            exclude("**/*x86-*", "**/*X86-*")
        }.files.sorted()
        if (skipPayload || apks.isEmpty()) {
            commandLine("true")
        } else {
            commandLine(
                mutableListOf("python3", checkerScript.absolutePath) +
                    apks.map { it.absolutePath }
            )
        }
    }
}
val phoneReleaseAssembles = arrayOf(
    "assemble", "assembleRelease", "assembleDebug",
    "assembleSmsRoleProofRelease", "assembleSmsRoleProofDebug",
)
tasks.matching { it.name in phoneReleaseAssembles }.configureEach {
    finalizedBy(baseModulesCheck)
}

// ---------------------------------------------------------------------------
// Issue #834: stage the pinned Moonshine model set into the generated assets
// tree (assets/moonshine/medium-streaming-en/<8 files>) before AGP merges
// assets. Incremental Sync: only the 8 canonical files are copied.
// ---------------------------------------------------------------------------
if (moonshineEngine && moonshineModelsDir != null) {
    val modelsDir = moonshineModelsDir
    val stageMoonshineModels = tasks.register<Sync>("stageMoonshineModels") {
        from(modelsDir) { include(moonshineAssetFiles) }
        // Eager dir resolution: buildDirectory is fixed at configuration time
        // and Sync.into does not take a Provider on every supported Gradle.
        into(moonshineAssetsDir.get().dir("moonshine/medium-streaming-en"))
    }
    tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }
        .configureEach { dependsOn(stageMoonshineModels) }
    tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(stageMoonshineModels) }
}

// ---------------------------------------------------------------------------
// Issue #834: stage the four pinned Qualcomm libraries of the folder's libs/
// into lib/arm64-v8a only (generated/nemotronNpuJni/arm64-v8a/). Only the
// four canonical files are copied (SHA-256 checked above), so an extra
// file in the source folder can never leak into the APK.
// ---------------------------------------------------------------------------
if (nemotronNpu) {
    val stageNemotronNpuLibs = tasks.register<Sync>("stageNemotronNpuLibs") {
        from(npuLibsDir!!) { include(nemotronNpuLibShas.keys) }
        into(nemotronNpuJniDir.get().dir("arm64-v8a"))
    }
    tasks.matching { it.name.startsWith("merge") && it.name.endsWith("NativeLibs") }
        .configureEach { dependsOn(stageNemotronNpuLibs) }
    tasks.matching { it.name.startsWith("verify") && it.name.endsWith("16kNativeInputs") }
        .configureEach { dependsOn(stageNemotronNpuLibs) }
    val stageQnnNotice = tasks.register<Sync>("stageQnnNotice") {
        from(npuCaptionsFolder!!) { include("NOTICE.txt") }
        rename { "qnn-NOTICE-full.txt" }
        into(npuNoticeDir.get().dir("licenses"))
    }
    tasks.matching { it.name == "preBuild" }
        .configureEach { dependsOn(stageNemotronNpuLibs, stageQnnNotice) }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

// ---------------------------------------------------------------------------
// #828: TLS client certificate for the private report intake. Optional: without
// it the app has no Send button and never contacts the intake. It ends up in the
// APK, where anyone can read it, so it is a filter, not proof of a genuine app.
// Settings and effect on reproducible builds: docs/RELEASING.md, sections 9, 10.
// ---------------------------------------------------------------------------
fun reportClientFile(property: String, variable: String): File? =
    providers.gradleProperty(property).orElse(providers.environmentVariable(variable)).orNull
        ?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
            val file = rootProject.file(path).canonicalFile
            if (!file.isFile || !file.canRead()) {
                throw GradleException("$property / $variable: cannot read the file $file")
            }
            if (file.startsWith(rootDir.canonicalFile)) {
                throw GradleException("$property / $variable: keep the file outside the source tree: $file")
            }
            file
        }

val reportClientCert = reportClientFile("reportClientCertFile", "EVENSTEVEN_REPORT_CLIENT_CERT_FILE")
val reportClientKey = reportClientFile("reportClientKeyFile", "EVENSTEVEN_REPORT_CLIENT_KEY_FILE")
if ((reportClientCert == null) != (reportClientKey == null)) {
    throw GradleException(
        "The report client certificate needs both reportClientCertFile and reportClientKeyFile, or neither " +
            "(docs/RELEASING.md, section 9)"
    )
}

@org.gradle.work.DisableCachingByDefault(because = "The output holds a private key")
abstract class GenerateReportClientCertificate : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val certificateFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val keyFile: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** The messages name the file, never its content. */
    @TaskAction
    fun generate() {
        val certificatePem = block(certificateFile.get().asFile, "CERTIFICATE")
        val keyPem = block(keyFile.get().asFile, "PRIVATE KEY")
        val matches = try {
            val publicKey = CertificateFactory.getInstance("X.509")
                .generateCertificate(certificatePem.byteInputStream()).publicKey
            val base64 = keyPem.lines().filterNot { it.startsWith("-----") }.joinToString("")
            val privateKey = KeyFactory.getInstance(publicKey.algorithm)
                .generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)))
            val algorithm = if (publicKey.algorithm == "EC") "SHA256withECDSA" else "SHA256withRSA"
            val sample = "report".toByteArray()
            val signature = Signature.getInstance(algorithm)
                .run { initSign(privateKey); update(sample); sign() }
            Signature.getInstance(algorithm)
                .run { initVerify(publicKey); update(sample); verify(signature) }
        } catch (e: Exception) {
            throw GradleException("The report client certificate or its key is damaged or of an unknown kind (${e.javaClass.simpleName})")
        }
        if (!matches) throw GradleException("The report client key does not belong to the report client certificate")
        outputDir.get().asFile.resolve("report-client.pem").writeText(certificatePem + keyPem)
    }

    /** Only the wanted block: files often carry comments or other blocks around it. */
    private fun block(file: File, label: String): String {
        val begin = "-----BEGIN $label-----"
        val end = "-----END $label-----"
        val text = file.readText()
        if (begin !in text || end !in text.substringAfter(begin)) {
            throw GradleException("$file has no '$begin' block (docs/RELEASING.md, section 9)")
        }
        val base64 = text.substringAfter(begin).substringBefore(end).lines().map { it.trim() }.filter { it.isNotEmpty() }
        return (listOf(begin) + base64 + end).joinToString("\n", postfix = "\n")
    }
}

if (reportClientCert != null && reportClientKey != null) {
    val generate = tasks.register<GenerateReportClientCertificate>("generateReportClientCertificate") {
        certificateFile.set(reportClientCert)
        keyFile.set(reportClientKey)
    }
    androidComponents.onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(generate, GenerateReportClientCertificate::outputDir)
    }
}
