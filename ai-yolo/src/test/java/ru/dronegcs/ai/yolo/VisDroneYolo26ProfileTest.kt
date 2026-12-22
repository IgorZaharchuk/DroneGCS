package ru.dronegcs.ai.yolo

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.NormalizedBox

class VisDroneYolo26ProfileTest {
    @Test
    fun declaresTheExportedVisDroneYolo26sTensorContract() {
        assertEquals(1024, VisDroneYolo26Profile.INPUT_SIZE)
        assertEquals(14, VisDroneYolo26Profile.DETECTION_ATTRIBUTES)
        assertEquals(21_504, VisDroneYolo26Profile.DETECTION_CANDIDATES)
        assertEquals(128, VisDroneYolo26Profile.P3_CHANNELS)
        assertEquals(128, VisDroneYolo26Profile.P3_GRID_SIZE)
        assertEquals(512, VisDroneYolo26Profile.DESCRIPTOR_VALUES_PER_DETECTION)

        val config = VisDroneYolo26Profile.decoderConfig
        assertEquals(10, config.classCount)
        assertEquals(YoloOutputLayout.CHANNELS_FIRST, config.outputLayout)
        assertEquals(YoloBoxFormat.LEFT_TOP_RIGHT_BOTTOM, config.boxFormat)
        assertEquals(YoloScoreActivation.NONE, config.scoreActivation)
        assertEquals(YoloCoordinateUnits.MODEL_PIXELS, config.coordinateUnits)
        assertEquals(VisDroneLabels.names, config.classNames)
        assertEquals(VisDroneLabels.canonicalGroupIds, config.classGroupIds)
    }

    @Test
    fun validatesExactDetectionOutputShapeAndLength() {
        VisDroneYolo26Profile.validateDetectionOutput(
            YoloOutputTensor(
                intArrayOf(1, 14, 21_504),
                FloatArray(14 * 21_504),
            ),
        )
        assertThrows(IllegalArgumentException::class.java) {
            VisDroneYolo26Profile.validateDetectionOutput(
                YoloOutputTensor(intArrayOf(1, 21_504, 14), FloatArray(14 * 21_504)),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            VisDroneYolo26Profile.validateDetectionOutput(
                YoloOutputTensor(intArrayOf(1, 14, 21_504), FloatArray(14 * 21_504 - 1)),
            )
        }
    }

    @Test
    fun mapsFourQuarterBoxSamplesIntoP3GridAndKeepsDetectionOrder() {
        val first = detection(0, NormalizedBox(0.25f, 0.25f, 0.75f, 0.75f))
        val second = detection(1, NormalizedBox(0f, 0f, 1f, 1f))
        assertArrayEquals(
            floatArrayOf(
                48f, 48f, 80f, 48f, 48f, 80f, 80f, 80f,
                32f, 32f, 96f, 32f, 32f, 96f, 96f, 96f,
            ),
            VisDroneYolo26Profile.p3SamplePoints(listOf(first, second)),
            0.0001f,
        )
    }

    @Test
    fun restoresW8a8NormalizedCoordinatesWithoutChangingScores() {
        val values = FloatArray(14 * 21_504)
        values[0] = 0.1f
        values[21_504] = 0.2f
        values[2 * 21_504] = 0.8f
        values[3 * 21_504] = 0.9f
        values[4 * 21_504] = 0.7f
        values[5 * 21_504] = Float.NaN

        VisDroneYolo26Profile.restoreNormalizedDetectionCoordinates(values)

        assertEquals(102.4f, values[0], 0.001f)
        assertEquals(204.8f, values[21_504], 0.001f)
        assertEquals(819.2f, values[2 * 21_504], 0.01f)
        assertEquals(921.6f, values[3 * 21_504], 0.01f)
        assertEquals(0.7f, values[4 * 21_504], 0f)
        assertEquals(true, values[5 * 21_504].isNaN())
    }

    @Test
    fun createsIdentityTransformForThe1024SquareCrop() {
        val transform = VisDroneYolo26Profile.cropTransform()
        assertEquals(1024, transform.sourceWidth)
        assertEquals(1024, transform.sourceHeight)
        assertEquals(1024, transform.targetWidth)
        assertEquals(1f, transform.scaleX, 0f)
        assertEquals(1f, transform.scaleY, 0f)
        assertEquals(0, transform.padLeft)
        assertEquals(0, transform.padTop)
    }

    private fun detection(classId: Int, box: NormalizedBox) = Detection(
        classId = classId,
        label = VisDroneLabels.names[classId],
        confidence = 0.9f,
        box = box,
    )
}
