pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven(url = "https://jitpack.io")
    }
}

rootProject.name = "DroneGCS"
include(":app", ":libausbc", ":libuvc", ":libnative")

project(":libausbc").projectDir = file("uvc/libausbc")
project(":libuvc").projectDir = file("uvc/libuvc")
project(":libnative").projectDir = file("uvc/libnative")
