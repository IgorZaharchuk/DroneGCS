plugins {
    id("com.android.application") version "9.5.0" apply false
    id("com.android.library") version "9.5.0" apply false
    id("org.jetbrains.kotlin.android") version "2.4.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.10" apply false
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
