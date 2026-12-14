plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ru.dronegcs.ai.backend.litert"
    compileSdk = 37
    defaultConfig { minSdk = 29 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("com.google.ai.edge.litert:litert:2.3.0")
    implementation("com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.3.0")
    // LiteRT 2.3.0 is built against QAIRT 2.50.0.260828.
    // The LiteRT artifact above supplies the dispatch/plugin; this Qualcomm
    // AAR supplies the QNN host and Hexagon runtime libraries (including
    // libQnnSystem.so) required by the HTP backend.
    runtimeOnly("com.qualcomm.qti:qnn-runtime:2.50.0")
    implementation(project(":ai-core"))
    implementation(project(":ai-preprocess"))
    implementation(project(":ai-yolo"))
}
