import com.android.build.api.dsl.ApplicationExtension
import org.gradle.api.file.RelativePath
import org.gradle.api.tasks.Sync

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val qnnLibsDir = providers.gradleProperty("npu.libs").orNull?.takeIf { it.isNotBlank() }
val droneGcsGitSha = providers.gradleProperty("dronegcs.gitSha")
    .orElse(providers.environmentVariable("GITHUB_SHA"))
    .getOrElse("unknown")
val qnnStage = layout.buildDirectory.dir("qnnJniLibs")

val releaseStorePath = System.getenv("ANDROID_KEYSTORE_PATH")
val releaseStorePassword = System.getenv("KEYSTORE_PASSWORD")
val releaseKeyAlias = System.getenv("KEY_ALIAS")
val releaseKeyPassword = System.getenv("KEY_PASSWORD")
val hasReleaseSigning = !releaseStorePath.isNullOrBlank() &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

val androidExtension = extensions.getByType<ApplicationExtension>()
androidExtension.apply {
    namespace = "ru.dronegcs.testlab"
    compileSdk = 37
    compileSdkMinor = 2
    ndkVersion = "28.1.13356709"

    buildFeatures {
        buildConfig = true
        compose = true
    }

    defaultConfig {
        applicationId = "ru.dronegcs.testlab"
        buildConfigField("String", "GIT_SHA", "\"$droneGcsGitSha\"")
        minSdk = 29
        targetSdk = 35
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++20")
            }
        }
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()?.let { it * 100 + (System.getenv("GITHUB_RUN_ATTEMPT")?.toIntOrNull() ?: 1) } ?: 1)
        versionName = "0.1.${System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1}"
    }

    if (hasReleaseSigning) {
        signingConfigs.create("stableRelease") {
            storeFile = file(releaseStorePath!!)
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("stableRelease")
            } else {
                signingConfigs.getByName("debug")
            }
            isMinifyEnabled = false
            isShrinkResources = false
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

    // Test Lab owns its diagnostic screens; shared CV code lives in dedicated modules.
    // Both APKs package the very same tracker .so produced by the Production Gradle task.
    sourceSets["main"].jniLibs.directories.add(rootProject.file("app/build/trackerRustJniLibs").absolutePath)

    if (qnnLibsDir != null) {
        sourceSets["main"].jniLibs.directories.add(qnnStage.get().asFile.absolutePath)
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
    }

    androidResources {
        noCompress += listOf("mp4", "zip")
    }
}

if (qnnLibsDir != null) {
    val stageQnnLibs = tasks.register<Sync>("stageQnnLibs") {
        from(qnnLibsDir) {
            include("**/libQnn*.so")
            eachFile { relativePath = RelativePath(true, name) }
        }
        includeEmptyDirs = false
        into(qnnStage.map { it.dir("arm64-v8a") })
    }
    tasks.named("preBuild") { dependsOn(stageQnnLibs) }
}

// Test Lab consumes the one tracker build from :app; no second Cargo build or target tree.
tasks.named("preBuild") { dependsOn(":app:buildProductionUltralyticsTracker") }

dependencies {
    testImplementation("junit:junit:4.13.2")
    // Test-only diagnostics and live video inputs are packaged only in the Test Lab APK.
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.fragment:fragment-ktx:1.8.9")
    implementation("androidx.camera:camera-camera2:1.5.3")
    implementation("androidx.camera:camera-lifecycle:1.5.3")
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation(project(":libausbc"))
    implementation(project(":libuvc"))
    implementation(project(":ai-core"))
    implementation(project(":ai-preprocess"))
    implementation(project(":ai-yolo"))
    implementation(project(":ai-backend-litert"))
    implementation(project(":root-core"))
    // Test Lab uses the LiteRT Kotlin API directly to create isolated per-profile HTP sessions.
    implementation("com.google.ai.edge.litert:litert:2.4.1")
    implementation("com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.4.1")
}
