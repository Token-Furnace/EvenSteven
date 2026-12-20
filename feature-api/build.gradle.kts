plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
    jacoco
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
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
    implementation(libs.kotlinx.coroutines.core.jvm)
    testImplementation(libs.junit)
    // Test-only JSON parsing for the #489 KAT vector file (runtime stays dependency-free).
    testImplementation("org.json:json:20240303")
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
}
