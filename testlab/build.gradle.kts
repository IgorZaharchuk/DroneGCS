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
val trackerRustDir = layout.projectDirectory.dir("tracker-rust")
val trackerJniStage = layout.buildDirectory.dir("trackerRustJniLibs")
val trackerRustTarget = "aarch64-linux-android"

android {
    namespace = "ru.dronegcs.testlab"
    compileSdk = 37
    compileSdkMinor = 2

    buildFeatures {
        buildConfig = true
        compose = true
    }

    defaultConfig {
        applicationId = "ru.dronegcs.testlab"
        buildConfigField("String", "GIT_SHA", "\"$droneGcsGitSha\"")
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-testlab"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Compile the exact Production screens and capture adapters into the separate Test Lab APK.
    sourceSets["main"].java.srcDir(rootProject.file("app/src/main/java"))
    sourceSets["main"].jniLibs.srcDir(trackerJniStage)

    if (qnnLibsDir != null) {
        sourceSets["main"].jniLibs.srcDir(qnnStage.get().asFile)
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
    }

    androidResources {
        noCompress += "mp4"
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
    // Production UI and live video inputs are shared verbatim with the Test Lab APK.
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

val trackerNdkLinker = android.ndkDirectory.resolve(
    "toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang",
)
val buildUltralyticsTracker by tasks.registering(Exec::class) {
    group = "build"
    description = "Build the Test Lab-only Rust Ultralytics Tracker for Android arm64"
    workingDir(trackerRustDir.asFile)
    environment("CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER", trackerNdkLinker.absolutePath)
    commandLine("cargo", "build", "--release", "--target", trackerRustTarget)
    inputs.files(fileTree(trackerRustDir) { exclude("target/**") })
    outputs.file(
        trackerJniStage.map { it.file("arm64-v8a/libdronegcs_ultralytics_tracker.so") },
    )
    doLast {
        copy {
            from(
                trackerRustDir.file(
                    "target/aarch64-linux-android/release/libdronegcs_ultralytics_tracker.so",
                ).asFile,
            )
            into(trackerJniStage.get().dir("arm64-v8a").asFile)
        }
    }
}
tasks.named("preBuild") { dependsOn(buildUltralyticsTracker) }
