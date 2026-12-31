pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "VideoMirror"

include(":core")   // Pairing and connection. Plain Kotlin, so its tests need no device.
include(":rtc")    // Picture and sound
include(":shared") // What both apps have in common: identity, Wi-Fi, colors and icon
include(":tv")     // The Fire TV app
include(":phone")  // The phone app
