package ru.dronegcs.ai.yolo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.NormalizedBox

class NonMaximumSuppressionTest {
    private fun detection(classId: Int, confidence: Float, box: NormalizedBox) =
        Detection(classId, "class-$classId", confidence, box)

    @Test
    fun suppressesSameClassDuplicates() {
        val detections = listOf(
            detection(2, 0.95f, NormalizedBox(0.10f, 0.10f, 0.70f, 0.70f)),
            detection(2, 0.80f, NormalizedBox(0.11f, 0.11f, 0.71f, 0.71f)),
        )
        assertEquals(1, NonMaximumSuppression.apply(detections, 0.45f, classAware = true).size)
    }

    @Test
    fun classAwareModePreservesLegitimateCrossClassOverlap() {
        val detections = listOf(
            detection(0, 0.95f, NormalizedBox(0.10f, 0.10f, 0.90f, 0.90f)),
            detection(1, 0.90f, NormalizedBox(0.15f, 0.15f, 0.85f, 0.85f)),
        )
        assertEquals(2, NonMaximumSuppression.apply(detections, 0.45f, classAware = true).size)
    }

    @Test
    @Ignore("known release-gate gap: requires explicit cross-class duplicate policy and a false-suppression guard")
    fun nearIdenticalCrossClassDuplicateIsSuppressedWithoutDroppingDistinctOverlappingObjects() {
        val duplicate = listOf(
            detection(7, 0.96f, NormalizedBox(0.10f, 0.10f, 0.80f, 0.80f)),
            detection(2, 0.93f, NormalizedBox(0.105f, 0.105f, 0.805f, 0.805f)),
        )
        assertEquals(1, NonMaximumSuppression.apply(duplicate, 0.80f, classAware = false).size)
        // The positive control above ensures a future cross-class rule is not applied blindly.
        val distinct = listOf(
            detection(0, 0.95f, NormalizedBox(0.10f, 0.10f, 0.65f, 0.90f)),
            detection(1, 0.91f, NormalizedBox(0.35f, 0.10f, 0.90f, 0.90f)),
        )
        assertEquals(2, NonMaximumSuppression.apply(distinct, 0.80f, classAware = true).size)
    }

    @Test
    fun canonicalGroupsSuppressCrossSubclassDuplicatesButKeepSourceClass() {
        val detections = listOf(
            detection(2, 0.96f, NormalizedBox(0.10f, 0.10f, 0.80f, 0.80f)), // bicycle
            detection(6, 0.93f, NormalizedBox(0.11f, 0.11f, 0.81f, 0.81f)), // tricycle
        )
        val kept = NonMaximumSuppression.apply(
            detections,
            iouThreshold = 0.80f,
            classAware = true,
            classGroupIds = VisDroneLabels.canonicalGroupIds,
        )
        assertEquals(1, kept.size)
        assertEquals(2, kept.single().classId)
        assertEquals("class-2", kept.single().label)
    }

    @Test
    fun differentCanonicalGroupsKeepLegitimateOverlap() {
        val detections = listOf(
            detection(0, 0.96f, NormalizedBox(0.10f, 0.10f, 0.80f, 0.80f)), // pedestrian
            detection(3, 0.93f, NormalizedBox(0.11f, 0.11f, 0.81f, 0.81f)), // car
        )
        assertEquals(2, NonMaximumSuppression.apply(
            detections, 0.80f, classAware = true,
            classGroupIds = VisDroneLabels.canonicalGroupIds,
        ).size)
    }

    @Test
    fun maxDetectionsIsEnforcedAfterConfidenceSorting() {
        val detections = (0 until 8).map { index ->
            val left = index * 0.11f
            detection(index, 0.5f + index * 0.05f, NormalizedBox(left, 0.1f, left + 0.05f, 0.2f))
        }
        val kept = NonMaximumSuppression.apply(detections, 0.45f, maxDetections = 3)
        assertEquals(3, kept.size)
        assertTrue(kept.zipWithNext().all { (a, b) -> a.confidence >= b.confidence })
    }
}
