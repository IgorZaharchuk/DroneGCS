import java.security.MessageDigest
import java.io.File
import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val yoloKitAar = layout.projectDirectory.file("libs/yolokit-v0.2.0.aar")
val downloadYoloKitAar = tasks.register("downloadYoloKitAar") {
    outputs.file(yoloKitAar)
    doLast {
        val target = yoloKitAar.asFile
        fun sha256(file: java.io.File): String =
            MessageDigest.getInstance("SHA-256")
                .digest(file.readBytes())
                .joinToString("") { "%02x".format(it) }

        val expectedSha256 = "df208f1468348d762f710a3e6eb1f47c2dd12f45fddf9f42f4c6c3c706f6b536"
        if (target.isFile && sha256(target) == expectedSha256) return@doLast

        target.parentFile.mkdirs()
        val temporary = File(target.parentFile, "${target.name}.download")
        temporary.delete()
        URL("https://github.com/gd182/YoloKit/releases/download/v0.2.0/yolokit-v0.2.0.aar")
            .openStream().use { input ->
                temporary.outputStream().use { output -> input.copyTo(output) }
            }
        check(sha256(temporary) == expectedSha256) {
            "YoloKit AAR SHA-256 verification failed"
        }
        check(temporary.renameTo(target)) { "Could not install downloaded YoloKit AAR" }
    }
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
            useLegacyPackaging = true
            excludes += listOf(
                "**/libQnnDsp*.so",
                "**/libQnnGpu.so",
                "**/libQnnHtpPrepare.so",
            )
        }
    }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.fragment:fragment-ktx:1.8.9")

    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Customized AUSBC source is prepared by scripts/prepare_uvc.sh in CI.
    implementation(project(":libausbc"))

    // YoloKit v0.2.0: ncnn/Vulkan fallback plus optional Qualcomm QNN/HTP.
    implementation(files(yoloKitAar).builtBy(downloadYoloKitAar))
    implementation("com.qualcomm.qti:qnn-runtime:2.50.0")
}
