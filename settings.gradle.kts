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
include(
    ":app",
    ":testlab",
    ":libausbc",
    ":libuvc",
    ":libnative",
    ":ai-core",
    ":ai-preprocess",
    ":ai-yolo",
    ":ai-backend-ncnn",
    ":ai-backend-litert",
    ":root-core",
    ":root-core-bootstrap",
)

project(":root-core").projectDir = file("external/Android-RootCore/root-core")
project(":root-core-bootstrap").projectDir = file("external/Android-RootCore/root-core-bootstrap")

project(":libausbc").projectDir = file("uvc/libausbc")
project(":libuvc").projectDir = file("uvc/libuvc")
project(":libnative").projectDir = file("uvc/libnative")
