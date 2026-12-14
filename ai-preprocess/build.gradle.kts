plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ru.dronegcs.ai.preprocess"
    compileSdk = 37
    defaultConfig {
        minSdk = 29
        externalNativeBuild {
            cmake { cppFlags += listOf("-std=c++17") }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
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
