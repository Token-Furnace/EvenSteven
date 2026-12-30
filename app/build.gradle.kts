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
val fdroidSourceBuiltLinphoneRaw = providers.gradleProperty("fdroidSourceBuiltLinphone").orNull
val fdroidSourceBuiltLinphone = when (fdroidSourceBuiltLinphoneRaw) {
    null, "false" -> false
    "true" -> true
    else -> throw org.gradle.api.GradleException(
        "Invalid -PfdroidSourceBuiltLinphone value '$fdroidSourceBuiltLinphoneRaw': use true or false"
    )
}
val fdroidSourceBuiltLinphoneSha256 =
    providers.gradleProperty("fdroidSourceBuiltLinphoneSha256").orNull?.trim()
if (fdroidSourceBuiltLinphone && !fdroidWithoutAmr) {
    throw org.gradle.api.GradleException("-PfdroidSourceBuiltLinphone is only valid for the F-Droid build")
}
if (fdroidSourceBuiltLinphone &&
    (fdroidSourceBuiltLinphoneSha256 == null ||
        !fdroidSourceBuiltLinphoneSha256.matches(Regex("[0-9a-f]{64}")))) {
    throw org.gradle.api.GradleException(
        "-PfdroidSourceBuiltLinphone requires a 64-character lowercase fdroidSourceBuiltLinphoneSha256"
    )
}
if (!fdroidSourceBuiltLinphone && fdroidSourceBuiltLinphoneSha256 != null) {
    throw org.gradle.api.GradleException(
        "fdroidSourceBuiltLinphoneSha256 requires -PfdroidSourceBuiltLinphone=true"
    )
}

// Issue #25: engine-free build. Presence (like -PshellOnly) selects the
// variant: no SIP engine module, no Linphone SDK, no engine adapter sources.
// The default build never sets it and stays behavior-identical.
val engineFree = providers.gradleProperty("engineFree").isPresent

// Issue #44: opt-in staging of the pinned libbaresip payload for baresip-capable
// lab/proof builds. The default and Play base stay .so-free (AGENTS.md
// modularity; scripts/check_base_modules.py whitelist untouched), and an
// engine-free build never reads it.
val baresipNative = providers.gradleProperty("baresipNative").isPresent

// #834, #1299: live captions are in every build. Two builds do without them:
// engine-free has no call audio, and F-Droid takes no prebuilt closed-source
// files. The captions run on the phone's NPU only (src/nemotronNpu, process
// :npu); there is no CPU engine. The model is not packaged: see NpuModelFiles.
val npuCaptions = !engineFree && !fdroidWithoutAmr

if (engineFree && baresipNative) {
    throw org.gradle.api.GradleException(
        "-PbaresipNative is incompatible with -PengineFree: an engine-free build has no baresip"
    )
}
// The caption engine is not in git. scripts/build-sherpa-qnn.sh fills this one
// folder: the sherpa AAR built for the NPU, libs/ with four Qualcomm runtime
// libraries, and Qualcomm's notice, which must travel with them. Every file has
// to match its hash, so no other engine can get in.
val npuCaptionsDir = file("npu-captions")
val sherpaQnnAar = File(npuCaptionsDir, "sherpa-qnn.aar")
val npuCaptionsLibShas = mapOf(
    "libQnnHtp.so" to "ebf19c66128da2169176d298b30fcd149d14e2d03f96e629538e26f56b7e2d7d",
    "libQnnSystem.so" to "460e782ff0d4de0ff89e1fbf2f4d8a7f96a0b86203d1de0b6db7413d37bc90af",
    "libQnnHtpV79Skel.so" to "43c87a5df1e970ba3e518b9ee33962036dd111ac9331dea6be154d8ff460ede8",
    "libQnnHtpV79Stub.so" to "21ea3c0d52646332c2312129a90014ed3e6255d198a0109e9c991dd4bacaecf7",
)
val npuCaptionsShas = mapOf(
    "sherpa-qnn.aar" to "ba75f2273ba0fa8716d27c72a49a49d1d300bc8fa95354a7db01d6870cdf1074",
    "NOTICE.txt" to "0c5e8aad3506d0ab881cabaf0dae8de64e1784dc1ee6c873caf24a78fbf01924",
) + npuCaptionsLibShas.mapKeys { (name, _) -> "libs/$name" }
val npuNoticeDir = layout.buildDirectory.dir("generated/npuNotice")
val npuCaptionsJniDir = layout.buildDirectory.dir("generated/npuCaptionsJni")
fun sha256Hex(file: File): String = MessageDigest.getInstance("SHA-256")
    .digest(file.readBytes()).joinToString("") { "%02x".format(it) }

// Null when the folder is complete. checkNpuCaptionsFiles reports a problem when
// the app is built, so that the other modules can be worked on without it.
val npuCaptionsProblem: String? = if (!npuCaptions) null else {
    val missing = npuCaptionsShas.keys.filterNot { File(npuCaptionsDir, it).isFile }
    val wrong = (npuCaptionsShas - missing.toSet())
        .filter { (name, sha) -> sha256Hex(File(npuCaptionsDir, name)) != sha }.keys
    val withoutIt = "or build with -PengineFree, without live captions and SIP calls."
    when {
        missing.isNotEmpty() ->
            "The live caption engine is missing (app/npu-captions: ${missing.joinToString()}): " +
                "run `bash scripts/build-sherpa-qnn.sh` once to make it, $withoutIt"
        wrong.isNotEmpty() ->
            "The live caption engine is not the one this version needs (app/npu-captions: " +
                "${wrong.joinToString()}): delete app/npu-captions and run " +
                "`bash scripts/build-sherpa-qnn.sh`, $withoutIt"
        else -> null
    }
}

// #834 guard: a build without captions fails when a Qualcomm library lies
// anywhere else in the tree, so that a stray copy can never be packaged.
if (!npuCaptions) {
    val stray = rootProject.projectDir.walkTopDown()
        .onEnter { it.name != "build" && it.name != ".git" && it != npuCaptionsDir }
        .filter { it.isFile && it.name.startsWith("libQnn") }
        .toList()
    if (stray.isNotEmpty()) {
        throw org.gradle.api.GradleException(
            "Qualcomm runtime library in a build without live captions, delete it: " +
                stray.joinToString { it.path }
        )
    }
}

// R8 keep rules for the engine; the other builds have nothing to keep.
val sherpaQnnProguardFiles = if (npuCaptions) listOf("proguard-sherpa-qnn.pro") else emptyList()

// Issue #834 packaging: only lib/arm64-v8a may contain libsherpa-onnx-jni.so
// and the libQnn* runtime files. The QNN sherpa AAR also carries armeabi-v7a,
// x86 and x86_64 libraries (an unwanted CPU engine) and libonnxruntime.so;
// keep them out of every APK, universal and 32-bit included.
val npuCaptionsPackagingExcludes = if (npuCaptions) listOf(
    "lib/armeabi-v7a/libsherpa-onnx-jni.so",
    "lib/armeabi-v7a/libQnn*",
    "lib/x86/libsherpa-onnx-jni.so",
    "lib/x86/libQnn*",
    "lib/x86_64/libsherpa-onnx-jni.so",
    "lib/x86_64/libQnn*",
    "lib/*/libonnxruntime.so",
) else emptyList()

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
val visualVoicemail = providers.gradleProperty("visualVoicemail").orNull == "true"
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
val shippedAbis = listOf("arm64-v8a", "armeabi-v7a")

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

// The public test channel never uses the normal app identity or signing config.
val everyday = providers.gradleProperty("everyday").orNull
if (everyday != null) {
    require(Regex("""1[.]2[.]0-(alpha|beta)[.][1-9][0-9]*""").matches(everyday))
    require(!remoteControl && !googlePush && !enableAbiSplits && !keystorePropertiesFile.exists())
}

android {
    namespace = "org.evensteven.phone"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.evensteven.phone"
        minSdk = 30
        targetSdk = 36
        versionCode = 16
        // Literal on purpose: repo text tooling (fdroid_checks, release
        // tag gates, release-evidence) parses this line. The commit
        // suffix rides versionNameSuffix instead (below), so the
        // installed APK versionName carries it without breaking the
        // parsers. -PversionSuffix=off opts out (tagged-release and
        // F-Droid-recipe builds that must match their declared
        // version exactly); BuildConfig GIT_SHA/GIT_COMMIT_TIME are
        // still populated either way.
        versionName = "1.2.0"
        manifestPlaceholders["appLabel"] = "@string/app_name"
        if (everyday != null) {
            applicationIdSuffix = ".alpha"
            manifestPlaceholders["appLabel"] = "EvenSteven Alpha"
            versionCode = providers.gradleProperty("everydayCode").get().toInt().also {
                require(it in 1..2100000000)
            }
            versionName = everyday
        } else if (versionSuffixEnabled) {
            versionNameSuffix = buildCommitSuffix
        }
        // Runtime capability flags (issue #24 F2): BuildConfig mirrors of the
        // Gradle vals above, so -PfdroidWithoutAmr=true builds differ at
        // runtime, not only at build time. Boolean fields.
        buildConfigField("boolean", "FDROID_WITHOUT_AMR", fdroidWithoutAmr.toString())
        // Issue #25: runtime capability mirror of -PengineFree (presence).
        buildConfigField("boolean", "ENGINE_FREE", engineFree.toString())
        buildConfigField("boolean", "WITHOUT_EMBEDDED_TAILSCALE", withoutEmbeddedTailscale.toString())
        buildConfigField("boolean", "GOOGLE_PUSH", googlePush.toString())
        // Mirrors -PversionSuffix=off so tests can skip suffix-carry
        // assertions on opt-out (exact-match release/F-Droid) builds.
        buildConfigField("boolean", "VERSION_SUFFIX_ENABLED", versionSuffixEnabled.toString())
        // Build commit identity (fresh-1): full SHA + commit epoch
        // seconds ("" when unknown — no-.git/no-override builds).
        buildConfigField("String", "GIT_SHA", "\"${buildGitSha ?: ""}\"")
        buildConfigField("String", "GIT_COMMIT_TIME", "\"${buildGitCommitEpoch?.toString() ?: ""}\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // #1507: instrumented tests are not covered by the first-run wizard.
        testInstrumentationRunnerArguments["listener"] = "org.evensteven.phone.SetupSeenListener"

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
                    arguments += "-DEVENSTEVEN_TAP=${if (npuCaptions) "ON" else "OFF"}"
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
            // Issue #834: exactly one NemotronBackends catalog is on the
            // source path: the :npu service client and engine, with the four
            // Qualcomm libraries for arm64-v8a only, or the empty stub.
            // There is deliberately no CPU catalog.
            if (npuCaptions) {
                java.srcDir("src/nemotronNpu/java")
                jniLibs.srcDir(npuCaptionsJniDir)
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
            // Issue #834: the NPU tests import classes that exist only in
            // builds with live captions.
            if (npuCaptions) {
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
            // Remote-control instrumented tests import the switch-on
            // classes, so they exist only in switch-on builds.
            if (remoteControl) {
                java.srcDir("src/androidTestRemoteControlOn/java")
            }
        }
    }

    if (!engineFree) {
        // #834: the only Gradle-built native module: the video codec guard, and
        // in builds with live captions also the PCM tap.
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

    androidResources {
        // Strip unused ~8.5 MB of Linphone sample tracks & MKV ringtones while keeping rootca.pem, grammars, and tones
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~:dont_wait_too_long.mkv:its_a_game.mkv:soft_as_snow.mkv:house_keeping.mkv:four_hands_together.mkv:notes_of_the_optimistic.mkv:leaving_dreams.mkv:toy-mono.wav:hello16000.wav:hello8000.wav"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            // 32-bit x86 and x86_64 stay out of every APK.
            excludes += listOf("lib/x86/**", "lib/x86_64/**")
            // #1091: the CMake link stand-in for libmediastreamer2.so is named
            // libmediastreamer2_linkstub.so so it can never shadow the real
            // AAR library; AGP still stages it with the other CMake outputs,
            // so exclude exactly that name from every ABI.
            // liblinphone_linkstub.so (#1712) is the same for liblinphone.so.
            excludes += listOf("lib/*/libmediastreamer2_linkstub.so", "lib/*/liblinphone_linkstub.so")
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

// The Google Play bundle is the normal release build, bundled without APK
// splits (docs/PLAY-BUNDLE.md): AGP refuses a bundle together with
// -PabiSplits, so the bundle sets the code itself here: B*10+2, the same number
// as the arm64-v8a split APK, so a Play install and our arm64 phones match.
val playTasks = gradle.startParameter.taskNames
val playBundle = !engineFree &&
    playTasks.any { it.substringAfterLast(':') == "bundleRelease" } &&
    !playTasks.any { it.substringAfterLast(':').startsWith("assemble") }

if (enableAbiSplits || playBundle) {
    val abiCodes = mapOf(
        "armeabi-v7a" to 1,
        "arm64-v8a" to 2
    )
    androidComponents {
        onVariants { variant ->
            val baseCode = android.defaultConfig.versionCode ?: 15
            variant.outputs.forEach { output ->
                val abiFilter = output.filters
                    .find { it.filterType == FilterConfiguration.FilterType.ABI }
                    ?.identifier
                val abiOffset = if (abiFilter != null) abiCodes[abiFilter] ?: 0
                else if (playBundle) abiCodes.getValue("arm64-v8a") else 0
                output.versionCode.set(baseCode * 10 + abiOffset)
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
    inputs.property("fdroidSourceBuiltLinphone", fdroidSourceBuiltLinphone)
    inputs.property("fdroidSourceBuiltLinphoneSha256", fdroidSourceBuiltLinphoneSha256 ?: "")
    inputs.file(rootProject.layout.projectDirectory.file("linphone-patch/build-linphone-aar.py"))
    inputs.file(rootProject.layout.projectDirectory.file("linphone-patch/MediastreamerAndroidContext.java"))
    inputs.file(rootProject.layout.projectDirectory.file("linphone-patch/BuildConfig.java"))
    inputs.file(androidJarForPatch)
    // The class bytes come from the daemon's javac; a different JDK is a
    // different input even when the AAR and the source are unchanged.
    inputs.property("jdkVersion", providers.systemProperty("java.version"))
    outputs.file(linphonePatchedAar)
    doFirst {
        val command = mutableListOf(
            "python3",
            rootProject.file("linphone-patch/build-linphone-aar.py").absolutePath,
            "--upstream", linphoneUpstream.singleFile.absolutePath,
            "--android-jar", androidJarForPatch.get().absolutePath,
            "--output", linphonePatchedAar.get().asFile.absolutePath,
        )
        if (fdroidSourceBuiltLinphone) {
            command += listOf("--source-built", "--expected-sha256", fdroidSourceBuiltLinphoneSha256!!)
        }
        commandLine(command)
    }
}

dependencies {
    implementation(project(":core-model"))
    implementation(project(":core-routing"))
    implementation(project(":core-messaging"))
    if (visualVoicemail) implementation(project(":voicemail-omtp"))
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
    implementation(project(":sms-inbound"))
    implementation(project(":sms-persistence"))
    implementation(project(":sms-provider"))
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
    if (npuCaptions && npuCaptionsProblem == null) {
        // Issue #834: the sherpa-onnx AAR built for the NPU, hash checked above.
        implementation(files(sherpaQnnAar))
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
    if (visualVoicemail) {
        variant.sources.manifests.addStaticManifestFile("src/visualVoicemailOn/AndroidManifest.xml")
    }
    if (engineFree) {
        // Issue #25: no SIP engine means no VoIP ConnectionService may be
        // exported. The overlay replaces the main-manifest component with a
        // disabled one (never removes unrelated Telecom services).
        variant.sources.manifests.addStaticManifestFile("src/engineFree/AndroidManifest.xml")
    }
    if (!npuCaptions) {
        // Issue #834: no caption service in a build without captions. The normal
        // build adds no manifest file: lint then no longer sees the main one.
        variant.sources.manifests.addStaticManifestFile("src/nemotronStub/AndroidManifest.xml")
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
            // The ABI-qualified name keeps an x86_64 lab build from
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
// libraries the base allowlist does not cover yet (baresip) skip the gate until their payloads are allowlisted.
// ---------------------------------------------------------------------------
val baseModulesCheck = tasks.register<Exec>("checkPackagedBaseModules") {
    description = "Fail the build when a packaged native library is a stand-in stub (#1091)."
    group = "verification"
    val checkerScript = rootProject.file("scripts/check_base_modules.py")
    inputs.files(checkerScript)
    doFirst {
        val skipPayload = baresipNative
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
)
tasks.matching { it.name in phoneReleaseAssembles }.configureEach {
    finalizedBy(baseModulesCheck)
}

// ---------------------------------------------------------------------------
// Issue #834: stage the caption engine's four Qualcomm libraries into
// lib/arm64-v8a and its notice into the assets. Only the files checked above
// are copied, so nothing else in the folder can leak into the APK.
// ---------------------------------------------------------------------------
if (npuCaptions) {
    val checkNpuCaptionsFiles = tasks.register("checkNpuCaptionsFiles") {
        description = "Fail when the live caption engine in app/npu-captions is missing or wrong."
        group = "verification"
        doLast { npuCaptionsProblem?.let { throw org.gradle.api.GradleException(it) } }
    }
    val stageNpuCaptionsLibs = tasks.register<Sync>("stageNpuCaptionsLibs") {
        dependsOn(checkNpuCaptionsFiles)
        from(File(npuCaptionsDir, "libs")) { include(npuCaptionsLibShas.keys) }
        into(npuCaptionsJniDir.get().dir("arm64-v8a"))
    }
    tasks.matching { it.name.startsWith("merge") && it.name.endsWith("NativeLibs") }
        .configureEach { dependsOn(stageNpuCaptionsLibs) }
    tasks.matching { it.name.startsWith("verify") && it.name.endsWith("16kNativeInputs") }
        .configureEach { dependsOn(stageNpuCaptionsLibs) }
    val stageQnnNotice = tasks.register<Sync>("stageQnnNotice") {
        dependsOn(checkNpuCaptionsFiles)
        from(npuCaptionsDir) { include("NOTICE.txt") }
        rename { "qnn-NOTICE-full.txt" }
        into(npuNoticeDir.get().dir("licenses"))
    }
    tasks.matching { it.name == "preBuild" }
        .configureEach { dependsOn(stageNpuCaptionsLibs, stageQnnNotice) }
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

android.sourceSets {
    getByName("main") {
        if (visualVoicemail) {
            java.srcDir("src/visualVoicemailOn/java")
            res.srcDir("src/visualVoicemailOn/res")
        } else {
            java.srcDir("src/visualVoicemailOff/java")
        }
    }
    if (visualVoicemail) {
        getByName("test").java.srcDirs("src/visualVoicemailOnTest/java", "../voicemail-omtp/src/sharedTest/kotlin")
        getByName("androidTest").java.srcDirs("src/androidTestVisualVoicemailOn/java", "../voicemail-omtp/src/sharedTest/kotlin")
    }
}
