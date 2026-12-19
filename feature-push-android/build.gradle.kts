// Android adapter slice of :feature-push (#19 slice 2): manifest, UnifiedPush
// protocol/receiver and the raise-to-foreground service live here so the
// pure-JVM contracts module stays dependency-free for :data consumers.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "org.evensteven.phone.push"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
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
    // Contracts, wire constants and pure routing live in the JVM leaf.
    implementation(project(":feature-push"))
}
