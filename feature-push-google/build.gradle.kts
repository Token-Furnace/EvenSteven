// Optional Google push transport (push goal slice 7, arch-core).
//
// Switch semantics (#708) — identical value parsing in settings.gradle.kts
// (module include) and app/build.gradle.kts (dependency + BuildConfig),
// pinned by scripts/test_feature_flags.py and scripts/test_dep_guard.py:
//   absent           = OFF  module not included; free build clean
//   -PgooglePush     = ON   bare/empty value (documented opt-in preserved)
//   -PgooglePush=true= ON   (=TRUE any case)
//   -PgooglePush=false= OFF  same as absent (pre-#708 presence bug fixed)
//   any other value = rejected at configuration before any project configures
// settings.gradle.kts additionally rejects -PfdroidWithoutAmr=true together
// with Google ON before building (F-Droid forbids bundled Firebase/GMS).
// The default/free build never sees this module, so no
// com.google.firebase / com.google.android.gms artifact can enter the free
// APK. See docs/remote-api/google-push-research.md.
//
// No google-services plugin and no google-services.json: the Firebase
// options are plain Gradle properties passed at build time (never
// committed). Without them the provider reports UNAVAILABLE_CONFIGURED
// instead of pretending to be registered.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

// Firebase options for this build. Empty when the property is not given.
fun quotedProperty(name: String): String {
    val raw = providers.gradleProperty(name).orElse("").get()
    val escaped = raw.replace("\\", "\\\\").replace("\"", "\\\"")
    return "\"$escaped\""
}

android {
    namespace = "org.evensteven.phone.googlepush"
    compileSdk = 36

    defaultConfig {
        minSdk = 30
        buildConfigField("String", "FIREBASE_APPLICATION_ID", quotedProperty("googlePushAppId"))
        buildConfigField("String", "FIREBASE_API_KEY", quotedProperty("googlePushApiKey"))
        buildConfigField("String", "FIREBASE_PROJECT_ID", quotedProperty("googlePushProjectId"))
        buildConfigField("String", "FIREBASE_SENDER_ID", quotedProperty("googlePushSenderId"))
        buildConfigField("String", "FIREBASE_STORAGE_BUCKET", quotedProperty("googlePushStorageBucket"))
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // PushProvider/PushLifecycle/PushWakeCallbacks contracts (shared with
    // the UnifiedPush and direct-ntfy transports).
    implementation(project(":feature-push"))
    implementation(libs.firebase.messaging)
    testImplementation(libs.junit)
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}
