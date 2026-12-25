pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Google's Maven Central mirror first: repo.maven.apache.org rate-limits (429) under CI load;
        // the mirror serves identical artifacts, so checksum/dependency verification is unchanged.
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        mavenCentral()
        maven {
            url = uri("https://download.linphone.org/maven_repository/")
            content {
                includeGroupByRegex("org\\.linphone.*")
            }
        }
    }
}

rootProject.name = "EvenSteven"
// :ui owns the reusable main-screen presentation state, events and navigation
// extracted from :app's ui package (#20); screens that still reach app-only
// packages stay app-side until those packages move down (see docs/UI-SPLIT.md).
include(":shell", ":shell-ui", ":shell-settings", ":core-model")
// :ui is full-app only (below): it depends on the telecom-sim and
// feature-api modules, which the standalone shell must not configure (#20 slice 3).
include(":core-routing")
include(":core-messaging")
include(":feature-push")

// Optional Google (FCM) push transport switch (#708): value semantics,
// identical parsing in app/build.gradle.kts (pinned by
// scripts/test_feature_flags.py). Absent or =false = OFF (free build never
// contains com.google.firebase / com.google.android.gms); bare
// -PgooglePush (empty value) and =true = ON (any case, ignoreCase =
// true; documented bare opt-in preserved); =false = OFF same as absent;
// any other value is rejected here, before any project is
// configured. Inherited values (gradle.properties) parse identically via
// providers.gradleProperty. The F-Droid recipe sets
// fdroidWithoutAmr=true in gradle.properties; combining it with Google
// push ON is rejected before building (F-Droid forbids bundled
// Firebase/GMS).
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
if (googlePush && providers.gradleProperty("fdroidWithoutAmr").orNull == "true") {
    throw org.gradle.api.GradleException(
        "-PgooglePush (bare/true) is incompatible with -PfdroidWithoutAmr=true: " +
            "F-Droid builds must not bundle Firebase/GMS (issue #708)"
    )
}
// Remote-control switch (#489): identical value semantics to -PgooglePush,
// parsed again in app/build.gradle.kts (source sets remoteControlOn/Off,
// module edge) and pinned by scripts/test_feature_flags.py. Absent or
// =false = OFF; bare -PremoteControl (empty value) and =true = ON (any
// case); any other value is rejected here too, before any project is
// configured, so -PshellOnly builds cannot bypass the fail-closed parse.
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
if (remoteControl && providers.gradleProperty("withoutEmbeddedTailscale").orNull == "true") {
    throw org.gradle.api.GradleException(
        "-PremoteControl=true is incompatible with -PwithoutEmbeddedTailscale=true: " +
            "the switch-on tailnet relay needs the bridge AAR"
    )
}
// Optional ML Kit captions engine (#834): presence semantics, parsed again in
// app/build.gradle.kts (source sets mlkitFull/mlkitStub, no separate module;
// pinned by scripts/test_feature_flags.py). Bare -PmlkitEngine and
// -PmlkitEngine=<any value> are ON (isPresent, like engineFree); omit the
// property entirely to disable -- =false does NOT disable it. Rejected here,
// before any project configures, together with engineFree and with the
// F-Droid recipe's fdroidWithoutAmr=true (F-Droid forbids Google deps); the
// app module repeats both rejections beside its mlkitEngine val so either
// copy alone is a pinned, fail-closed guard.
val mlkitEngine = providers.gradleProperty("mlkitEngine").isPresent
if (mlkitEngine && providers.gradleProperty("engineFree").isPresent) {
    throw org.gradle.api.GradleException(
        "-PmlkitEngine is incompatible with -PengineFree: " +
            "ML Kit captions require the full engine build (issue #834)"
    )
}
if (mlkitEngine && providers.gradleProperty("fdroidWithoutAmr").orNull == "true") {
    throw org.gradle.api.GradleException(
        "-PmlkitEngine is incompatible with -PfdroidWithoutAmr=true: " +
            "F-Droid builds must not bundle Google ML Kit (issue #834)"
    )
}
if (!providers.gradleProperty("shellOnly").isPresent) {
    include(":app", ":feature-api", ":screening-core")
    // Lab/debug-only remote-control wire classes (#489), split out of
    // :feature-api: :app consumes this module with debugImplementation
    // only, so no release variant puts it on its runtime classpath (see
    // docs/REMOTE-CONTROL.md). Full-app only, like :feature-api.
    include(":feature-remotecontrol")
    // Android adapter layer for push (receiver/service/protocol): only in
    // the full app build, never the standalone shell.
    include(":feature-push-android")
    // Optional Google (FCM) push transport (parsed above): only when the
    // switch is ON, so the free build never contains
    // com.google.firebase / com.google.android.gms
    // (scripts/check_dep_guard.py proves the confinement).
    if (googlePush) {
        include(":feature-push-google")
    }
    include(":data")
    // #851 event-log foundation: encrypted (SQLCipher) Room storage shared
    // by every lane. Full-app only: the standalone shell has no event log
    // and must stay free of the native SQLCipher library (check_dep_guard /
    // check_shell_graph).
    include(":eventlog")
    include(":sip-api")
    include(":telecom-sim")
    include(":ui")
    // Issue #25: an engine-free build drops the baresip engine module; the
    // app then discovers no SIP provider and SIP surfaces stay unavailable.
    // Presence selects the variant, mirroring the shellOnly guard above.
    if (!providers.gradleProperty("engineFree").isPresent) {
        include(":engine-baresip")
        include(":engine-linphone")
    }
    include(":sms-persistence", ":sms-provider", ":sms-inbound")
}
