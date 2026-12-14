plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "ru.dronegcs"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "ru.dronegcs"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


    buildFeatures {
        compose = true
    }

    packaging {
        jniLibs {
            // Qualcomm HTP runtime libraries need real filesystem paths for DSP loading.
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.fragment:fragment-ktx:1.8.9")
    implementation("androidx.camera:camera-camera2:1.5.3")
    implementation("androidx.camera:camera-lifecycle:1.5.3")
    implementation("androidx.camera:camera-view:1.5.3")

    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Customized AUSBC source is prepared by scripts/prepare_uvc.sh in CI.
    implementation(project(":libausbc"))

    // Modular AI engine foundation; capture remains in the existing UVC modules.
    implementation(project(":ai-core"))
    implementation(project(":ai-preprocess"))
    implementation(project(":ai-yolo"))
    implementation(project(":ai-backend-ncnn"))
    implementation(project(":ai-backend-litert"))
}
