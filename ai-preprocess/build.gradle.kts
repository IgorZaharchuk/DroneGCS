import com.android.build.api.dsl.LibraryExtension

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

val litertCcSdkDir = providers.gradleProperty("litert.cc.sdk").orNull

val androidExtension = extensions.getByType<LibraryExtension>()
androidExtension.apply {
    namespace = "ru.dronegcs.ai.preprocess"
    compileSdk = 37
    defaultConfig {
        minSdk = 29
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++20")
                arguments += listOf("-DCMAKE_EXPORT_COMPILE_COMMANDS=ON")
                if (!litertCcSdkDir.isNullOrBlank()) {
                    arguments += listOf("-DLITERT_CC_SDK_DIR=$litertCcSdkDir")
                }
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":ai-core"))
    testImplementation("junit:junit:4.13.2")
}
