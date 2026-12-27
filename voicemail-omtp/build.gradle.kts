// Carrier visual voicemail protocol (GSMA TS.46 / OMTP): pure JVM, no Android and no SMS sending.
plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    testImplementation(libs.junit)
}

// The scripted mailbox server is shared with the app's device tests.
sourceSets.test { kotlin.srcDir("src/sharedTest/kotlin") }
