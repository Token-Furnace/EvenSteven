// #851 event-log foundation: the one encrypted storage boundary every lane
// writes through (schema, storage, retention, masking/export). Full-app only
// (settings.gradle.kts includes it beside :data), never in the :shell
// closure. Room 2.8.5 is KSP-only (no kapt), SQLCipher provides whole-database
// encryption at rest (Steve's Option A, 2026-12-21).
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

android {
    namespace = "org.evensteven.phone.eventlog"
    compileSdk = 36

    defaultConfig {
        // Unchanged for this slice: the minSdk 33 bump is a separate PR
        // (Steve's no-back-compat decision, #851).
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Room keeps the v1 schema JSON in the repo so every later migration has a
// checked-in baseline (androidx.room docs: "Export schemas").
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    // api: the app adapter uses the generated DAO/database types directly
    // (one storage layer, no second facade to maintain).
    api(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)
    implementation(libs.sqlcipher.android)
    implementation(libs.kotlinx.coroutines.android)
    // #851 step 3: the encrypted SIP-accounts store maps core-model's
    // SipAccount (pure Kotlin, no Android types).
    implementation(project(":core-model"))

    testImplementation(libs.junit)
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}
