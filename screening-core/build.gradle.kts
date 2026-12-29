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
    api(project(":feature-api"))
    // Platform org.json at runtime (Android supplies it); compile-only
    // here so :screening-core stays dependency-light, reference impl for tests.
    compileOnly("org.json:json:20240303")
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
}

tasks.test {
    inputs.file(rootProject.file("screening-core/testdata/country-identities.tsv"))
    val manifest = rootProject.layout.projectDirectory.file("app/src/main/AndroidManifest.xml")
    inputs.file(manifest)
    environment("EVENSTEVEN_MANIFEST", manifest.asFile.absolutePath)
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
}
