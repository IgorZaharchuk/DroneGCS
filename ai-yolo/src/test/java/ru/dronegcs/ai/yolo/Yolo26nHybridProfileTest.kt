package ru.dronegcs.ai.yolo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.NormalizedBox

class Yolo26nHybridProfileTest {
    @Test
    fun exposesPinnedHybridClassOrderAndNativeAbi() {
        assertEquals(
            listOf("person", "car", "bus", "truck", "two_three_wheeler", "airplane", "bird", "train", "boat", "animal"),
            Yolo26nHybridProfile.CLASS_NAMES,
        )
        assertEquals(64, Yolo26nHybridProfile.P3_CHANNELS)
        assertEquals(256, Yolo26nHybridProfile.DESCRIPTOR_VALUES_PER_DETECTION)
        assertEquals(listOf(0, 2, 2, 2, 1, 3, 4, 5, 6, 7), Yolo26nHybridProfile.CANONICAL_GROUP_IDS)
        assertEquals("yolo26n-hybrid-10class-1024-w8a8", Yolo26nHybridProfile.W8A8_PROFILE_ID)
    }

    @Test
    fun validatesDetectionTensorAndRestoresNormalizedBoxes() {
        val values = FloatArray(14 * 21_504)
        values[0] = 0.25f
        values[21_504] = 0.5f
        Yolo26nHybridProfile.restoreNormalizedDetectionCoordinates(values)
        assertEquals(256f, values[0], 0f)
        assertEquals(512f, values[21_504], 0f)
        Yolo26nHybridProfile.validateDetectionOutput(
            YoloOutputTensor(intArrayOf(1, 14, 21_504), values)
        )
    }

    @Test
    fun buildsFourPointP3SamplingCoordinates() {
        val detection = Detection(
            classId = 0,
            label = "person",
            confidence = 0.9f,
            box = NormalizedBox(0.25f, 0.25f, 0.75f, 0.75f),
        )
        val points = Yolo26nHybridProfile.p3SamplePoints(listOf(detection))
        assertEquals(8, points.size)
        assertTrue(points.all { it in 0f..128f })
    }
}
