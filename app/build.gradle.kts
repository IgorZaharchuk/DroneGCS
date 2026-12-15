plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val qnnLibsDir = providers.gradleProperty("npu.libs").orNull?.takeIf { it.isNotBlank() }
val qnnStage = layout.buildDirectory.dir("qnnJniLibs")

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
        testInstrumentationRunner = "android.test.InstrumentationTestRunner"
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
            // HTP DSP loading needs real filesystem paths for runtime libraries.
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
    }

    if (qnnLibsDir != null) {
        sourceSets["main"].jniLibs.srcDir(qnnStage.get().asFile)
    }
}

if (qnnLibsDir != null) {
    val stageQnnLibs by tasks.registering(Sync::class) {
        from(qnnLibsDir) {
            include("**/libQnn*.so")
            eachFile { relativePath = RelativePath(true, name) }
        }
        includeEmptyDirs = false
        into(qnnStage.map { it.dir("arm64-v8a") })
    }
    tasks.named("preBuild") { dependsOn(stageQnnLibs) }
}

dependencies {
    androidTestImplementation("junit:junit:4.13.2")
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

    implementation(project(":libausbc"))
    implementation(project(":ai-core"))
    implementation(project(":ai-preprocess"))
    implementation(project(":ai-yolo"))
    implementation(project(":ai-backend-ncnn"))
    implementation(project(":ai-backend-litert"))
}
