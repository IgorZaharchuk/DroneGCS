plugins {
    id("com.android.application") version "9.5.0" apply false
    id("com.android.library") version "9.5.0" apply false
    id("org.jetbrains.kotlin.android") version "2.4.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.10" apply false
}

allprojects {
    configurations.configureEach {
        // Kotlin 1.8+ folds the JDK 7/8 extension classes into kotlin-stdlib.
        // Exclude legacy split artifacts pulled by older UVC test dependencies.
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk7")
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk8")
    }
}

extra["versionNameString"] = "3.6.0"
extra["versionCode"] = 129
extra["versionCompiler"] = 37
extra["versionTarget"] = 35
extra["minSdkVersion"] = 23
extra["javaSourceCompatibility"] = JavaVersion.VERSION_1_8
extra["javaTargetCompatibility"] = JavaVersion.VERSION_1_8
extra["androidXVersion"] = "1.7.1"
extra["ndkVersion"] = "28.1.13356709"
extra["coreKtx"] = "1.18.0"
extra["materialVersion"] = "1.13.0"
extra["constraintlayoutVersion"] = "2.2.1"
