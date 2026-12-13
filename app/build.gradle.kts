plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val liteRtVersion = "2.3.0"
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
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    if (qnnLibsDir != null) {
        sourceSets["main"].jniLibs.srcDir(qnnStage.get().asFile)
        packaging {
            jniLibs {
                useLegacyPackaging = true
                keepDebugSymbols += "**/*.so"
            }
        }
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
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.fragment:fragment-ktx:1.8.9")

    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // LiteRT CompiledModel. Qualcomm's proprietary QNN binaries are staged from
    // QAIRT 2.50 in CI and are never committed to source control.
    implementation("com.google.ai.edge.litert:litert:$liteRtVersion")
    if (qnnLibsDir != null) {
        implementation("com.google.ai.edge.litert:litert-npu-runtime-qualcomm:$liteRtVersion")
    }

    // Customized AUSBC source is prepared by scripts/prepare_uvc.sh in CI.
    implementation(project(":libausbc"))
}
