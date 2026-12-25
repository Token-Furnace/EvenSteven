plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
    jacoco
}

// #remote-removal Play gate: the remote-control core (org.evensteven.remotecontrol)
// compiles only outside the Play bundle (-PplayShip=true). The Play variant
// compiles the no-op seam replacements in src/remoteControlStub instead, so
// the Play dex carries no org/evensteven/remotecontrol class; lab and every
// other build keep the full core byte-identical via the typealiases in
// src/remoteControlFull (StreamSeamAliases).
val playShipSeam = providers.gradleProperty("playShip").orNull == "true"

sourceSets {
    getByName("main") {
        if (!playShipSeam) {
            kotlin.srcDir("src/remoteControlFull/kotlin")
        } else {
            kotlin.srcDir("src/remoteControlStub/kotlin")
        }
    }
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
    implementation(libs.kotlinx.coroutines.core)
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
