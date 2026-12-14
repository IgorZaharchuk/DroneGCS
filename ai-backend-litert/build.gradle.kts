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
    // LiteRT 2.4.1 is built against QAIRT 2.51.1.261002.
    implementation("com.google.ai.edge.litert:litert:2.4.1")
    implementation("com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.4.1")
    // The LiteRT artifact supplies the Qualcomm dispatch/compiler plugin;
    // this licensed Qualcomm AAR supplies QNN host and Hexagon runtime libs.
    runtimeOnly("com.qualcomm.qti:qnn-runtime:2.51.1")
    implementation(project(":ai-core"))
    implementation(project(":ai-preprocess"))
    implementation(project(":ai-yolo"))
}
