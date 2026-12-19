pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven {
            url = uri("https://download.linphone.org/maven_repository/")
            content {
                includeGroupByRegex("org\\.linphone.*")
            }
        }
    }
}

rootProject.name = "EvenSteven"
include(":shell", ":shell-ui", ":shell-settings", ":core-model")
include(":core-routing")
include(":core-messaging")
include(":feature-push")
if (!providers.gradleProperty("shellOnly").isPresent) {
    include(":app", ":feature-api", ":screening-core")
    // Android adapter layer for push (receiver/service/protocol): only in
    // the full app build, never the standalone shell.
    include(":feature-push-android")
    include(":data")
    include(":sip-api")
    include(":telecom-sim")
    include(":engine-baresip")
    include(":sms-persistence", ":sms-provider", ":sms-inbound")
}
