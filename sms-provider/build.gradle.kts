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
    api(project(":feature-api"))
    // InboundAlertMode/decideInboundAlert are the single alert-policy
    // source of truth and appear in RoleGatedSmsProvider's public API.
    api(project(":sms-inbound"))
    testImplementation(libs.junit)
}
