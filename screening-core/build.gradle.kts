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
    testImplementation(libs.junit)
}

sourceSets {
    test {
        resources.srcDir(rootProject.layout.projectDirectory.dir("testdata"))
    }
}

tasks.test {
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
