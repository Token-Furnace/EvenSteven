plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "org.evensteven.phone.sip"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":sip-api"))
    implementation(project(":core-model"))
    implementation(project(":core-routing"))
    implementation(project(":feature-api"))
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
