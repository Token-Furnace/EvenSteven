// Android adapter slice of :feature-push (#19 slices 2-3): manifest,
// UnifiedPush protocol/receiver, raise-to-foreground service and the push
// notification manager (session state machine in :feature-push) live here so
// the pure-JVM contracts module stays dependency-free for :data consumers.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "org.evensteven.phone.push"
    compileSdk = 36

    defaultConfig {
        minSdk = 33
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Contracts, wire constants and pure routing live in the JVM leaf.
    implementation(project(":feature-push"))
    // StateFlow bridge for the settings UI over the pure session state.
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}
