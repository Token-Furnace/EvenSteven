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

sourceSets {
    test {
        resources.srcDir(rootProject.layout.projectDirectory.dir("testdata"))
    }
}

dependencies {
    implementation(project(":core-model"))
    testImplementation(libs.junit)
}
