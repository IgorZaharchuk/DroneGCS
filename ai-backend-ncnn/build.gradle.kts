plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

val ncnnRoot = providers.gradleProperty("ncnn.root").orNull
    ?: error("Missing -Pncnn.root: the pinned NCNN Android Vulkan runtime must be staged by CI")

android {
    namespace = "ru.dronegcs.ai.backend.ncnn"
    compileSdk = 37
    defaultConfig {
        minSdk = 29
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake {
                arguments += "-DNCNN_ROOT=$ncnnRoot"
                arguments += "-DANDROID_STL=c++_shared"
                cppFlags += listOf("-std=c++17")
            }
        }
    }
    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt") }
    }
    sourceSets["main"].jniLibs.srcDir("$ncnnRoot/lib")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":ai-core"))
    implementation(project(":ai-preprocess"))
    implementation(project(":ai-yolo"))
}
