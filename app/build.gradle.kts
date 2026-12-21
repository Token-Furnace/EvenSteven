import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.type.ArtifactTypeDefinition
import com.android.build.api.variant.FilterConfiguration
import java.io.FileInputStream
import java.util.Properties
import java.net.URL
import java.security.MessageDigest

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

val smsRoleProof = providers.gradleProperty("smsRoleProof").orNull == "true"

// Non-Play SMS ship builds only (owner decision 2026-12-18, docs/SMS-NONPLAY-RELEASE.md):
// enables the smsRoleProof *release* variant for GitHub/F-Droid-style distribution.
// The Play build never sets either property, so it stays SMS-free by construction.
val smsProofShip = providers.gradleProperty("smsProofShip").orNull == "true"
if (smsProofShip && !smsRoleProof) {
    throw org.gradle.api.GradleException(
        "-PsmsProofShip=true requires -PsmsRoleProof=true (see docs/SMS-NONPLAY-RELEASE.md)"
    )
}

// Reporting-only in this slice: the AAR still ships in every build;
// AAR exclusion wiring is a #23 follow-up.
val withoutEmbeddedTailscale =
    providers.gradleProperty("withoutEmbeddedTailscale").orNull == "true"

// Optional Google (FCM) push transport switch (#708): value semantics,
// identical parsing in settings.gradle.kts (pinned by
// scripts/test_feature_flags.py). Absent or =false = OFF, so the
// free/default build has no com.google.firebase / com.google.android.gms
// artifact (scripts/check_dep_guard.py proves it); bare -PgooglePush
// (empty value) and =true = ON (documented bare opt-in preserved); any
// other value is rejected. settings.gradle.kts additionally rejects the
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

val whisperVersion = "1.9.6"
val whisperSha256 = "7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445"
val whisperSrcDir: File = (providers.gradleProperty("whisperSrc").orNull?.let { file(it) })
    ?: layout.buildDirectory.dir("whisper-src/whisper.cpp-$whisperVersion").get().asFile

val fetchWhisperCpp = tasks.register("fetchWhisperCpp") {
    description = "Download whisper.cpp $whisperVersion, verify SHA-256, extract (no-op when -PwhisperSrc or already present)."
    val out = whisperSrcDir
    val root = layout.buildDirectory.dir("whisper-src").get().asFile
    onlyIf { !providers.gradleProperty("whisperSrc").isPresent && !File(out, "CMakeLists.txt").exists() }
    doLast {
        root.mkdirs()
        val tgz = File(root, "whisper.cpp-$whisperVersion.tar.gz")
        URL("https://github.com/ggml-org/whisper.cpp/archive/refs/tags/v$whisperVersion.tar.gz").openStream().use { i ->
            tgz.outputStream().use { o -> i.copyTo(o) }
        }
        val got = MessageDigest.getInstance("SHA-256").digest(tgz.readBytes()).joinToString("") { "%02x".format(it) }
        check(got == whisperSha256) { "whisper.cpp tarball checksum mismatch: $got" }
        val rc = ProcessBuilder("tar", "xzf", tgz.absolutePath, "-C", root.absolutePath).inheritIO().start().waitFor()
        check(rc == 0) { "tar failed: $rc" }
    }
}
tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake") || name.startsWith("generateJsonModel")) {
        dependsOn(fetchWhisperCpp)
    }
}

android {
    namespace = "org.evensteven.phone"
    compileSdk = 36
    // simcap: pinned to what the builders have installed (no licences folder: nothing installs at build time).
    ndkVersion = "30.0.16248370"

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

    // simcap: whisper.cpp (MIT) JNI built from a pinned, checksum-verified source tarball fetched at
    // build time (not committed). Override with -PwhisperSrc=<extracted dir> for an offline build.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }
    defaultConfig {
        externalNativeBuild {
            cmake {
                arguments += listOf("-DWHISPER_SRC=${whisperSrcDir.absolutePath}", "-DANDROID_STL=c++_static")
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
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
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

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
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
        }
        getByName("test") {
            if (!engineFree) {
                // Engine-specific host tests live with the engine sources;
                // an engine-free build has neither the classes nor modules
                // they compile against.
                java.srcDir("src/engineFullTest/java")
            }
        }
    }

    lint {
        checkReleaseBuilds = true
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
            excludes += listOf("lib/x86/**", "lib/x86_64/**")
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            // Issue #25: each engine source registers its provider in the
            // same ServiceLoader file; merge the entries instead of failing
            // on (or silently keeping only one) duplicate resource paths.
            merges += "META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider"
        }
    }
}

if (enableAbiSplits) {
    val abiCodes = mapOf(
        "armeabi-v7a" to 1,
        "arm64-v8a" to 2
    )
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

dependencies {
    implementation(project(":core-model"))
    implementation(project(":core-routing"))
    implementation(project(":core-messaging"))
    implementation(project(":feature-push"))
    implementation(project(":feature-push-android"))
    if (googlePush) {
        // Optional Google push transport: the module is only in the build
        // with -PgooglePush (settings.gradle.kts), and this line is only
        // evaluated then, so the free build can never resolve it.
        implementation(project(":feature-push-google"))
    }
    implementation(project(":data"))
    implementation(project(":telecom-sim"))
    implementation(project(":feature-api"))
    implementation(project(":screening-core"))
    implementation(project(":sip-api"))
    if (!engineFree) {
        implementation(project(":engine-baresip"))
    }
    implementation(project(":shell-ui"))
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
    implementation(libs.conscrypt.android) // Apache-2.0; TLS 1.3 + exportKeyingMaterial for self-paired adb (simcap)
    implementation(libs.zxing.embedded) // QR scanner, Apache-2.0, decodes on the device
    if (!engineFree) {
        implementation(libs.linphone.sdk) {
            exclude(group = "com.google.firebase")
            exclude(group = "com.google.android.gms")
        }
    }
    implementation(files("libs/tailscale-bridge.aar"))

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
// compilation and cannot be inspected here; this repo has none. Those stay
// covered by the final APK gate (scripts/verify-16k-apk.py) wired as a
// required job in .github/workflows/android-ci.yml.
// ---------------------------------------------------------------------------
androidComponents.onVariants { variant ->
    if (engineFree) {
        // Issue #25: no SIP engine means no VoIP ConnectionService may be
        // exported. The overlay replaces the main-manifest component with a
        // disabled one (never removes unrelated Telecom services).
        variant.sources.manifests.addStaticManifestFile("src/engineFree/AndroidManifest.xml")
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
        inputs.files(nativeInputs)
        inputs.files(checkerScript, verifierScript)
        inputs.files(variant.sources.jniLibs!!.all)
        doFirst {
            val jniLibDirs = variant.sources.jniLibs!!.all.get().flatten()
                .map { it.asFile }.filter { it.exists() }
            val command = mutableListOf("python3", checkerScript.absolutePath)
            val shipped64 = shippedAbis.filter { it == "arm64-v8a" || it == "x86_64" }
            command += listOf("--abi", shipped64.joinToString(","), "--require-lib", "libgojni.so")
            if (!fdroidWithoutAmr && "arm64-v8a" in shipped64) {
                command += listOf("--require-lib", "arm64-v8a/libmsamr.so")
            }
            command += nativeInputs.files.map { it.absolutePath }
            command += jniLibDirs.map { it.absolutePath }
            commandLine(command)
        }
    }
    variant.lifecycleTasks.registerPreBuild(verifyTask)
}
