plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val qnnLibsDir = providers.gradleProperty("npu.libs").orNull?.takeIf { it.isNotBlank() }
val droneGcsGitSha = providers.gradleProperty("dronegcs.gitSha")
    .orElse(providers.environmentVariable("GITHUB_SHA"))
    .getOrElse("unknown")
val qnnStage = layout.buildDirectory.dir("qnnJniLibs")

android {
    namespace = "ru.dronegcs.testlab"
    compileSdk = 37
    compileSdkMinor = 2

    buildFeatures {
        buildConfig = true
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
    implementation(project(":ai-core"))
    implementation(project(":ai-preprocess"))
    implementation(project(":ai-yolo"))
    implementation(project(":ai-backend-litert"))
    implementation(project(":ai-backend-ncnn"))
    implementation(project(":root-core"))
    // Test Lab uses the LiteRT Kotlin API directly to create isolated per-profile HTP sessions.
    implementation("com.google.ai.edge.litert:litert:2.4.1")
    implementation("com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.4.1")
}