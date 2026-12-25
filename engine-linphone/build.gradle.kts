plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "org.evensteven.phone.sip"
    compileSdk = 36

    defaultConfig {
        minSdk = 33
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // #845 lab: LinphoneEngine checks BuildConfig.DEBUG (defense in depth;
    // the adb receiver exists only in the app's debug manifest).
    buildFeatures {
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation(project(":sip-api"))
    implementation(project(":core-model"))
    implementation(project(":core-routing"))
    implementation(project(":feature-api"))
    // #845 lab: LabAudioRegistry publishes the engine-confirmed session as
    // a StateFlow consumed by the in-call UI and ring hook.
    implementation(libs.kotlinx.coroutines.android)
    if (!providers.gradleProperty("engineFree").isPresent) {
        // api (not implementation): the app manifest's tools:node="remove"
        // FirebaseMessaging entry needs the SDK classes on the app lint
        // classpath (MissingClass otherwise), exactly as when :app declared
        // the SDK directly pre-#22.
        api(libs.linphone.sdk) {
            exclude(group = "com.google.firebase")
            exclude(group = "com.google.android.gms")
        }
    }
    testImplementation(libs.junit)
}
