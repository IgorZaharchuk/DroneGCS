package ru.dronegcs.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackLifecycleClassifierTest {
    private fun detection(id: Long, box: NormalizedBox, classId: Int = 0) =
        Detection(classId, "object", 0.9f, box, trackId = id)

    private val centerBox = NormalizedBox(0.4f, 0.4f, 0.6f, 0.6f)

    @Test
    fun detectsOutwardExitAcrossAllFourSourceFrameEdges() {
        val edgeBoxes = listOf(
            NormalizedBox(0.0f, 0.4f, 0.1f, 0.6f),
            NormalizedBox(0.9f, 0.4f, 1.0f, 0.6f),
            NormalizedBox(0.4f, 0.0f, 0.6f, 0.1f),
            NormalizedBox(0.4f, 0.9f, 0.6f, 1.0f),
        )
        edgeBoxes.forEach { edgeBox ->
            val classifier = TrackLifecycleClassifier()
            classifier.update(1_000_000_000L, listOf(detection(7L, centerBox)), 1920, 1080)
            val update = classifier.update(1_100_000_000L, listOf(detection(7L, edgeBox)), 1920, 1080)
            assertTrue(update.exitedTrackIds.contains(7L))
            assertTrue(update.events.any { it.kind == "exited_fov" && it.trackId == 7L })
            assertFalse(update.effectiveTrackIdsByClass.values.flatten().contains(7L))
        }
    }

    @Test
    fun outwardTrajectoryAtBoundaryIsClassifiedAsExitAfterMissingGrace() {
        val classifier = TrackLifecycleClassifier()
        classifier.update(
            1_000_000_000L,
            listOf(detection(8L, NormalizedBox(0.0075f, 0.4f, 0.1075f, 0.6f))),
            1920,
            1080,
        )
        val boundary = classifier.update(
            1_100_000_000L,
            listOf(detection(8L, NormalizedBox(0.006f, 0.4f, 0.106f, 0.6f))),
            1920,
            1080,
        )
        assertTrue(boundary.exitedTrackIds.isEmpty())

        val grace = classifier.update(1_200_000_000L, emptyList(), 1920, 1080)
        assertTrue(grace.effectiveTrackIdsByClass[0].orEmpty().contains(8L))
        val exited = classifier.update(1_300_000_000L, emptyList(), 1920, 1080)
        assertTrue(exited.exitedTrackIds.contains(8L))
        assertTrue(exited.events.any { it.kind == "exited_fov" })
    }

    @Test
    fun oneMissingResultGetsGraceAndInteriorLossIsNotClassifiedAsExit() {
        val classifier = TrackLifecycleClassifier()
        classifier.update(1_000_000_000L, listOf(detection(9L, centerBox)), 1920, 1080)

        val grace = classifier.update(1_100_000_000L, emptyList(), 1920, 1080)
        assertTrue(grace.effectiveTrackIdsByClass[0].orEmpty().contains(9L))
        assertTrue(grace.events.isEmpty())

        val lost = classifier.update(1_200_000_000L, emptyList(), 1920, 1080)
        assertFalse(lost.effectiveTrackIdsByClass.values.flatten().contains(9L))
        assertTrue(lost.exitedTrackIds.isEmpty())
        assertTrue(lost.events.any { it.kind == "temporarily_lost" && it.trackId == 9L })
    }

    @Test
    fun nearbyReplacementIdIsNotReportedAsANewObject() {
        val classifier = TrackLifecycleClassifier()
        classifier.update(1_000_000_000L, listOf(detection(10L, centerBox)), 1920, 1080)
        val replacement = classifier.update(
            1_100_000_000L,
            listOf(detection(11L, NormalizedBox(0.405f, 0.4f, 0.605f, 0.6f))),
            1920,
            1080,
        )
        assertTrue(replacement.events.any { it.kind == "track_id_reassigned" && it.trackId == 11L })
        assertFalse(replacement.events.any { it.kind == "new_track_acquired" && it.trackId == 11L })
        assertEquals(setOf(11L), replacement.effectiveTrackIdsByClass[0])
    }

    @Test
    fun strongCameraMotionSuppressesFalseBoundaryExit() {
        val classifier = TrackLifecycleClassifier()
        classifier.update(1_000_000_000L, listOf(detection(12L, centerBox)), 1920, 1080)
        val update = classifier.update(
            1_100_000_000L,
            listOf(detection(12L, NormalizedBox(0.0f, 0.4f, 0.1f, 0.6f))),
            1920,
            1080,
            cameraMotionMagnitudePx = 9f,
        )
        assertTrue(update.exitedTrackIds.isEmpty())
        assertTrue(update.effectiveTrackIdsByClass[0].orEmpty().contains(12L))
    }

    @Test
    fun newlyAcquiredBoundaryTrackIsReportedAsAnEntryCandidate() {
        val classifier = TrackLifecycleClassifier()
        val update = classifier.update(
            1_000_000_000L,
            listOf(detection(13L, NormalizedBox(0.0f, 0.4f, 0.08f, 0.6f))),
            1920,
            1080,
        )
        assertTrue(update.events.any { it.kind == "new_track_acquired" })
        assertTrue(update.events.any { it.kind == "object_entered_fov" && it.detail.contains("edge=left") })
    }
}
