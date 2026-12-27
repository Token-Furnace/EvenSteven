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
    implementation(project(":feature-push"))
    implementation(project(":screening-core"))
    // Platform org.json at runtime (Android supplies it); compile-only
    // here so :data stays dependency-light, reference impl for tests.
    // Same coordinate :app already uses for its unit tests.
    compileOnly("org.json:json:20240303")
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
}
