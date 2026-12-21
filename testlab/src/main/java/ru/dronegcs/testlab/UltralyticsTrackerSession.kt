package ru.dronegcs.testlab

/**
 * Test Lab uses the exact Production Kotlin/JNI adapter and native tracker session.
 * Keep this package-local alias so existing benchmark code remains readable.
 */
internal typealias UltralyticsTrackerSession =
    ru.dronegcs.ai.backend.litert.UltralyticsTrackerSession

internal typealias NativeTrackedDetection =
    ru.dronegcs.ai.backend.litert.NativeTrackedDetection
