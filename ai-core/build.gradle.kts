plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    testImplementation("junit:junit:4.13.2")
}

android {
    namespace = "ru.dronegcs.ai.core"
    compileSdk = 37
    defaultConfig { minSdk = 29 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
