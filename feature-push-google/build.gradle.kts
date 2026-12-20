// Optional Google push transport (push goal slice 7, arch-core).
//
// This module is compiled and shipped ONLY when -PgooglePush is present
// (settings.gradle.kts includes it under that guard; app/build.gradle.kts
// depends on it under the same guard). The default/free build never sees
// it, so no com.google.firebase / com.google.android.gms artifact can enter
// the free APK. See docs/remote-api/google-push-research.md.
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
        minSdk = 26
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

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // PushProvider/PushLifecycle/PushWakeCallbacks contracts (shared with
    // the UnifiedPush and direct-ntfy transports).
    implementation(project(":feature-push"))
    implementation(libs.firebase.messaging)
    testImplementation(libs.junit)
}
