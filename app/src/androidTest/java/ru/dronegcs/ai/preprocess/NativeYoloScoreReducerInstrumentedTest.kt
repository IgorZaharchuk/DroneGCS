package ru.dronegcs.ai.preprocess

import android.test.InstrumentationTestCase
import java.util.Random

/**
 * Runs on the Android device so the real ARM64 JNI/NEON implementation is exercised.
 * The Kotlin reducer below is deliberately simple and acts as the correctness oracle.
 */
class NativeYoloScoreReducerInstrumentedTest : InstrumentationTestCase() {

    fun testProductionYolo11ShapeMatchesKotlinReferenceRepeatedly() {
        assertTrue("Native preprocessing library was not loaded", NativeYoloScoreReducer.available)

        val candidateCount = 8400
        val classCount = 80
        val random = Random(0x594F4C4FL)
        val tensor = FloatArray((classCount + 4) * candidateCount) {
            random.nextFloat()
        }

        // Make four deterministic edge cases in the real [1, 84, 8400] layout.
        for (classIndex in 0 until classCount) {
            val plane = (4 + classIndex) * candidateCount
            tensor[plane] = 0.1f
            tensor[plane + 1] = 0f
            tensor[plane + 2] = when (classIndex % 3) {
                0 -> Float.NaN
                1 -> Float.POSITIVE_INFINITY
                else -> Float.NEGATIVE_INFINITY
            }
            tensor[plane + 3] = 0f
        }
        tensor[4 * candidateCount] = Float.NaN
        tensor[5 * candidateCount] = Float.POSITIVE_INFINITY
        tensor[10 * candidateCount + 1] = 0.25f
        tensor[11 * candidateCount + 1] = 0.25f // threshold boundary and tie
        tensor[12 * candidateCount + 2] = Float.NEGATIVE_INFINITY
        tensor[13 * candidateCount + 2] = Float.NaN
        tensor[14 * candidateCount + 3] = 0.75f
        tensor[15 * candidateCount + 3] = 0.75f // tie: lower class index wins

        val edgeExpected = reference(tensor, candidateCount, classCount, 0.25f)
        assertEquals(listOf(1, 3), edgeExpected.indices.toList())
        assertEquals(listOf(6, 10), edgeExpected.classes.toList())
        assertEquals(0.25f, edgeExpected.confidences[0], 0f)
        assertEquals(0.75f, edgeExpected.confidences[1], 0f)

        repeat(40) { iteration ->
            // Mutate only non-edge candidates, keeping the seed and test repeatable.
            val candidate = 100 + iteration * 197
            tensor[4 * candidateCount + candidate] = if (iteration % 2 == 0) 0.25f else 0.9f
            assertMatchesReference(tensor, candidateCount, classCount, 0.25f)
        }
    }

    fun testScalarTailEdgeCasesAndRepeatedJniCalls() {
        assertTrue("Native preprocessing library was not loaded", NativeYoloScoreReducer.available)

        val candidateCount = 7 // one four-lane NEON vector plus a three-element scalar tail
        val classCount = 3
        val tensor = FloatArray((classCount + 4) * candidateCount)

        // Candidate 0: no score reaches threshold.
        // Candidate 1: exact threshold.
        // Candidate 2: all scores non-finite.
        // Candidate 3: tie, first class wins.
        // Candidate 4: score is clamped to 1.
        // Candidate 5: negative values.
        // Candidate 6: ordinary score.
        tensor[4 * candidateCount + 0] = 0.1f
        tensor[5 * candidateCount + 0] = 0.2f
        tensor[6 * candidateCount + 0] = 0.0f

        tensor[4 * candidateCount + 1] = 0.25f
        tensor[5 * candidateCount + 1] = 0.1f
        tensor[6 * candidateCount + 1] = 0.0f

        tensor[4 * candidateCount + 2] = Float.NaN
        tensor[5 * candidateCount + 2] = Float.POSITIVE_INFINITY
        tensor[6 * candidateCount + 2] = Float.NEGATIVE_INFINITY

        tensor[4 * candidateCount + 3] = 0.8f
        tensor[5 * candidateCount + 3] = 0.8f
        tensor[6 * candidateCount + 3] = 0.1f

        tensor[4 * candidateCount + 4] = 1.5f
        tensor[5 * candidateCount + 4] = 0.1f
        tensor[6 * candidateCount + 4] = 0.2f

        tensor[4 * candidateCount + 5] = -0.5f
        tensor[5 * candidateCount + 5] = -0.2f
        tensor[6 * candidateCount + 5] = -0.1f

        tensor[4 * candidateCount + 6] = 0.1f
        tensor[5 * candidateCount + 6] = 0.7f
        tensor[6 * candidateCount + 6] = 0.2f

        val expected = reference(tensor, candidateCount, classCount, 0.25f)
        assertEquals(listOf(1, 3, 4, 6), expected.indices.toList())
        assertEquals(listOf(0, 0, 0, 1), expected.classes.toList())

        repeat(500) {
            assertMatchesReference(tensor, candidateCount, classCount, 0.25f)
        }

        val indices = IntArray(candidateCount)
        val classes = IntArray(candidateCount)
        val confidences = FloatArray(candidateCount)
        assertEquals(
            -1,
            NativeYoloScoreReducer.reduceChannelsFirst(
                tensor, candidateCount, classCount, Float.NaN,
                indices, classes, confidences,
            ),
        )
    }

    private fun assertMatchesReference(
        tensor: FloatArray,
        candidateCount: Int,
        classCount: Int,
        threshold: Float,
    ) {
        val expected = reference(tensor, candidateCount, classCount, threshold)
        val indices = IntArray(candidateCount) { -777 }
        val classes = IntArray(candidateCount) { -777 }
        val confidences = FloatArray(candidateCount) { -777f }

        val actualCount = NativeYoloScoreReducer.reduceChannelsFirst(
            tensor,
            candidateCount,
            classCount,
            threshold,
            indices,
            classes,
            confidences,
        )

        assertEquals("Accepted candidate count differs", expected.indices.size, actualCount)
        for (i in 0 until actualCount) {
            assertEquals("Candidate index at output $i", expected.indices[i], indices[i])
            assertEquals("Class index at output $i", expected.classes[i], classes[i])
            assertEquals("Confidence at output $i", expected.confidences[i], confidences[i], 1e-6f)
        }
    }

    private data class Expected(
        val indices: IntArray,
        val classes: IntArray,
        val confidences: FloatArray,
    )

    private fun reference(
        tensor: FloatArray,
        candidateCount: Int,
        classCount: Int,
        threshold: Float,
    ): Expected {
        val bestScores = FloatArray(candidateCount) { Float.NEGATIVE_INFINITY }
        val bestClasses = IntArray(candidateCount) { -1 }

        for (classIndex in 0 until classCount) {
            val planeOffset = (4 + classIndex) * candidateCount
            for (candidate in 0 until candidateCount) {
                val score = tensor[planeOffset + candidate]
                if (score.isFinite() && score > bestScores[candidate]) {
                    bestScores[candidate] = score
                    bestClasses[candidate] = classIndex
                }
            }
        }

        val indices = ArrayList<Int>()
        val classes = ArrayList<Int>()
        val confidences = ArrayList<Float>()
        for (candidate in 0 until candidateCount) {
            val score = bestScores[candidate]
            if (bestClasses[candidate] >= 0 && score >= threshold) {
                indices += candidate
                classes += bestClasses[candidate]
                confidences += score.coerceIn(0f, 1f)
            }
        }
        return Expected(indices.toIntArray(), classes.toIntArray(), confidences.toFloatArray())
    }
}
