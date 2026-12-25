package ru.dronegcs.ai.yolo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.NormalizedBox
import ru.dronegcs.ai.preprocess.LetterboxTransform

class YoloDecoderTest {
    private val transform = LetterboxTransform.fit(100, 100, 100, 100)

    @Test(expected = IllegalStateException::class)
    fun productionDecoderRejectsUnsupportedLayoutInsteadOfFallingBackToKotlin() {
        val output = tensor(intArrayOf(1, 1, 6), FloatArray(6))
        YoloDecoder(YoloDecoderConfig(classCount = 2)).decode(output, transform)
    }

    @Test
    fun decodesCandidatesFirstYoloV8StyleOutputAndRunsNms() {
        // [candidates, 4 box values + 2 class scores]
        val output = tensor(
            intArrayOf(1, 3, 6),
            floatArrayOf(
                50f, 50f, 40f, 40f, 0.90f, 0.10f,
                51f, 50f, 40f, 40f, 0.80f, 0.20f,
                50f, 50f, 40f, 40f, 0.10f, 0.95f,
            ),
        )

        val detections = decoder().decode(output, transform)

        assertEquals(2, detections.size)
        // Results are sorted by descending confidence.
        assertEquals("car", detections[0].label)
        assertEquals("person", detections[1].label)
        assertEquals(0.95f, detections[0].confidence, 0.0001f)
        assertEquals(0.30f, detections[1].box.left, 0.0001f)
        assertEquals(0.70f, detections[1].box.right, 0.0001f)
    }

    @Test
    fun keepsLowScoreRowsForTrackerWithoutShowingThemAsDetections() {
        val output = tensor(
            intArrayOf(1, 1, 5),
            floatArrayOf(50f, 50f, 20f, 20f, 0.10f),
        )
        val profile = YoloDecoder(
            YoloDecoderConfig(
                allowGenericScoreFallbackForTests = true,
                classCount = 1,
                confidenceThreshold = 0.25f,
                candidateConfidenceThreshold = 0.065f,
            ),
        ).decodeProfiled(output, transform)

        assertTrue(profile.detections.isEmpty())
        assertEquals(1, profile.trackerCandidates.size)
        assertEquals(1, profile.recoveryCandidates.size)
        assertEquals(0.10f, profile.trackerCandidates.single().confidence, 0.0001f)
    }

    @Test
    fun keepsNmsSuppressedRowsOnlyInLooseRecoveryCandidates() {
        val output = tensor(
            intArrayOf(1, 2, 5),
            floatArrayOf(
                50f, 50f, 40f, 40f, 0.95f,
                60f, 50f, 40f, 40f, 0.30f,
            ),
        )
        val profile = YoloDecoder(
            YoloDecoderConfig(
                allowGenericScoreFallbackForTests = true,
                classCount = 1,
                confidenceThreshold = 0.25f,
                candidateConfidenceThreshold = 0.065f,
                iouThreshold = 0.45f,
                recoveryIouThreshold = 0.8f,
            ),
        ).decodeProfiled(output, transform)

        assertEquals(1, profile.detections.size)
        assertEquals(1, profile.trackerCandidates.size)
        assertEquals(2, profile.recoveryCandidates.size)
        assertEquals(0.30f, profile.recoveryCandidates.last().confidence, 0.0001f)
    }

    @Test
    fun decodesChannelsFirstOutput() {
        // [1, attributes, candidates]
        val output = tensor(
            intArrayOf(1, 6, 2),
            floatArrayOf(
                50f, 25f, // x
                50f, 25f, // y
                20f, 10f, // width
                20f, 10f, // height
                0.8f, 0.1f, // class 0
                0.2f, 0.9f, // class 1
            ),
        )
        val detections = decoder(YoloOutputLayout.CHANNELS_FIRST).decode(output, transform)

        assertEquals(2, detections.size)
        // Candidate 2 has the higher confidence and is returned first.
        assertEquals(1, detections[0].classId)
        assertEquals(0, detections[1].classId)
    }

    @Test
    fun supportsObjectnessAndClassScoresWithSigmoid() {
        // [1, candidates, 5 + 2], logits for objectness and class scores.
        val output = tensor(
            intArrayOf(1, 1, 7),
            floatArrayOf(50f, 50f, 20f, 20f, 4f, 3f, -3f),
        )
        val config = YoloDecoderConfig(
                allowGenericScoreFallbackForTests = true,
            classCount = 2,
            scoreFormat = YoloScoreFormat.OBJECTNESS_AND_CLASS_SCORES,
            scoreActivation = YoloScoreActivation.SIGMOID,
            confidenceThreshold = 0.9f,
        )

        val detections = YoloDecoder(config).decode(output, transform)

        assertEquals(1, detections.size)
        assertTrue(detections.single().confidence > 0.9f)
    }

    @Test
    fun normalizedXyxyCoordinatesAreMappedAndPaddingIsIgnored() {
        val letterbox = LetterboxTransform.fit(200, 100, 100, 100)
        // Content occupies y=25..75. First candidate is in top padding.
        val output = tensor(
            intArrayOf(1, 2, 6),
            floatArrayOf(
                0.1f, 0.05f, 0.3f, 0.2f, 0.9f, 0.1f,
                0.25f, 0.375f, 0.75f, 0.625f, 0.8f, 0.2f,
            ),
        )
        val config = YoloDecoderConfig(
                allowGenericScoreFallbackForTests = true,
            classCount = 2,
            boxFormat = YoloBoxFormat.LEFT_TOP_RIGHT_BOTTOM,
            coordinateUnits = YoloCoordinateUnits.NORMALIZED,
            classNames = listOf("person", "car"),
        )

        val detections = YoloDecoder(config).decode(output, letterbox)

        assertEquals(1, detections.size)
        assertEquals(0.25f, detections.single().box.top, 0.001f)
        assertEquals(0.75f, detections.single().box.bottom, 0.001f)
    }

    @Test
    fun decodesNormalizedCenterXywhCoordinatesFromLiteRtYolo11() {
        val letterbox = LetterboxTransform.fit(200, 100, 100, 100)
        // YOLO11 LiteRT output uses center-x, center-y, width and height in [0, 1].
        // The 200x100 source is letterboxed into a 100x100 canvas (25px top/bottom).
        val output = tensor(
            intArrayOf(1, 1, 6),
            floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f, 0.9f, 0.1f),
        )
        val config = YoloDecoderConfig(
                allowGenericScoreFallbackForTests = true,
            classCount = 2,
            classNames = listOf("person", "car"),
            boxFormat = YoloBoxFormat.CENTER_XY_WIDTH_HEIGHT,
            coordinateUnits = YoloCoordinateUnits.NORMALIZED,
        )

        val detections = YoloDecoder(config).decode(output, letterbox)

        assertEquals(1, detections.size)
        val box = detections.single().box
        assertEquals(0.25f, box.left, 0.001f)
        assertEquals(0.75f, box.right, 0.001f)
        assertEquals(0f, box.top, 0.001f)
        assertEquals(1f, box.bottom, 0.001f)
    }


    @Test
    fun appliesCanonicalVisDroneGroupsToBothTrackerAndRecoveryNms() {
        val values = FloatArray(2 * 14)
        values[0] = 50f
        values[1] = 50f
        values[2] = 40f
        values[3] = 40f
        values[4] = 0.95f // pedestrian
        values[14] = 51f
        values[15] = 50f
        values[16] = 40f
        values[17] = 40f
        values[18 + 1] = 0.90f // people
        val profile = YoloDecoder(
            YoloDecoderConfig(
                allowGenericScoreFallbackForTests = true,
                classCount = 10,
                classNames = VisDroneLabels.names,
                confidenceThreshold = 0.25f,
                candidateConfidenceThreshold = 0.065f,
                classGroupIds = VisDroneLabels.canonicalGroupIds,
            ),
        ).decodeProfiled(tensor(intArrayOf(1, 2, 14), values), transform)

        assertEquals(1, profile.trackerCandidates.size)
        assertEquals(1, profile.recoveryCandidates.size)
        assertEquals(0, profile.trackerCandidates.single().classId)
        assertEquals("pedestrian", profile.trackerCandidates.single().label)
    }

    @Test
    fun nmsCanBeClassAgnosticAndHonorsMaximum() {
        val first = detection(0, 0.9f)
        val second = detection(1, 0.8f)
        val third = detection(0, 0.7f)

        assertEquals(
            2,
            NonMaximumSuppression.apply(
                listOf(first, second, third),
                iouThreshold = 0.5f,
                classAware = true,
            ).size,
        )
        assertEquals(
            1,
            NonMaximumSuppression.apply(
                listOf(first, second, third),
                iouThreshold = 0.5f,
                classAware = false,
                maxDetections = 1,
            ).size,
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsAttributeCountThatDoesNotMatchConfiguration() {
        decoder().decode(tensor(intArrayOf(1, 1, 5), FloatArray(5)), transform)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBatchedOutputWithBatchLargerThanOne() {
        decoder().decode(tensor(intArrayOf(2, 1, 6), FloatArray(12)), transform)
    }

    private fun decoder(layout: YoloOutputLayout = YoloOutputLayout.CANDIDATES_FIRST) =
        YoloDecoder(
            YoloDecoderConfig(
                allowGenericScoreFallbackForTests = true,
                classCount = 2,
                classNames = listOf("person", "car"),
                outputLayout = layout,
                confidenceThreshold = 0.25f,
                iouThreshold = 0.45f,
            ),
        )

    private fun tensor(shape: IntArray, values: FloatArray) = YoloOutputTensor(shape, values)

    private fun detection(classId: Int, confidence: Float) = Detection(
        classId = classId,
        label = classId.toString(),
        confidence = confidence,
        box = NormalizedBox(0.1f, 0.1f, 0.9f, 0.9f),
    )
}
