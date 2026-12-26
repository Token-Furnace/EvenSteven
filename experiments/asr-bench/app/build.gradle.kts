plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Standalone #834 speech benchmark. Not part of the EvenSteven build.
// app/libs and app/src/main/jniLibs are filled by prepare-libs.sh (never committed).
android {
    namespace = "org.evensteven.asrbench"
    compileSdk = 36
    defaultConfig {
        applicationId = "org.evensteven.asrbench"
        minSdk = 33
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    buildTypes {
        // Debuggable on purpose: models go in and results come out through `run-as`.
        getByName("debug") { isDebuggable = true }
    }
    // The Hexagon loader needs real files on disk, so native libraries are extracted.
    packaging { jniLibs { useLegacyPackaging = true } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    // Not used by the bench. Same versions as EvenSteven's app, so the transitive androidx libraries of
    // moonshine-voice resolve to what the offline builder image holds.
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    // WorkManager only serves Moonshine's model download, which the bench does not use.
    implementation("ai.moonshine:moonshine-voice:0.1.6") { exclude(group = "androidx.work") }
    implementation("com.google.mlkit:genai-speech-recognition:1.0.0-beta1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation(files("libs/sherpa-static.aar", "libs/ort-qnn-classes.jar"))
}
