import com.android.build.api.dsl.ApplicationExtension
import org.gradle.api.file.RelativePath
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.Exec

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val qnnLibsDir = providers.gradleProperty("npu.libs").orNull?.takeIf { it.isNotBlank() }
val qnnStage = layout.buildDirectory.dir("qnnJniLibs")
val trackerRustDir = rootProject.layout.projectDirectory.dir("testlab/tracker-rust")
val trackerRustTarget = layout.buildDirectory.dir("trackerRustTarget")
val trackerJniStage = layout.buildDirectory.dir("trackerRustJniLibs")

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
    namespace = "ru.dronegcs"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "ru.dronegcs"
        minSdk = 29
        targetSdk = 35
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()?.let { it * 100 + (System.getenv("GITHUB_RUN_ATTEMPT")?.toIntOrNull() ?: 1) } ?: 1)
        versionName = "0.1.${System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1}"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
    }

    sourceSets["main"].jniLibs.directories.add(trackerJniStage.get().asFile.absolutePath)
    if (qnnLibsDir != null) {
        sourceSets["main"].jniLibs.directories.add(qnnStage.get().asFile.absolutePath)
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

val trackerRustLinker = androidComponents.sdkComponents.ndkDirectory.map {
    it.file("toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang").asFile
}

val buildProductionUltralyticsTracker = tasks.register<Exec>("buildProductionUltralyticsTracker") {
    group = "build"
    description = "Build the production Ultralytics tracker JNI library for Android arm64"
    workingDir(trackerRustDir.asFile)
    environment("CARGO_TARGET_DIR", trackerRustTarget.get().asFile.absolutePath)
    environment("CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER", trackerRustLinker.get().absolutePath)
    commandLine("cargo", "build", "--release", "--target", "aarch64-linux-android")
    inputs.files(fileTree(trackerRustDir) { exclude("target/**") })
    outputs.file(trackerJniStage.map { it.file("arm64-v8a/libdronegcs_ultralytics_tracker.so") })
    doLast {
        copy {
            from(trackerRustTarget.get().file("aarch64-linux-android/release/libdronegcs_ultralytics_tracker.so"))
            into(trackerJniStage.get().dir("arm64-v8a").asFile)
        }
    }
}
tasks.named("preBuild") { dependsOn(buildProductionUltralyticsTracker) }

dependencies {
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    implementation("androidx.activity:activity-compose:1.13.0")

    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation(project(":ai-core"))
    implementation(project(":ai-preprocess"))
    implementation(project(":ai-yolo"))
    implementation(project(":ai-backend-litert"))
}
