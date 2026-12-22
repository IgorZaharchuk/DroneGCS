package ru.dronegcs.testlab

import android.content.Context

/**
 * VisDrone tracker benchmark entry point.
 *
 * The previous benchmark was hard-wired to COCO 80-class YOLO26n FP32/W8A8
 * assets and their P3 contracts. Those model paths are intentionally removed.
 * The benchmark remains unavailable until a validated VisDrone model export
 * and its actual P3/HTP descriptor contract are staged for Test Lab.
 */
internal object UltralyticsTrackerVideoBenchmark {
    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        if (shouldStop()) {
            return TestOutcome(TestStatus.SKIP, "VisDrone benchmark cancelled before model readiness check")
        }
        return TestOutcome(
            TestStatus.SKIP,
            "VisDrone model benchmark is gated: no validated VisDrone checkpoint export is staged. " +
                "COCO 80-class assets and calibration profiles are removed; no COCO fallback is available."
        )
    }
}
