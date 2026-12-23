package ru.dronegcs.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class TrackerClassMetadataTest {
    @Test
    fun canonicalMappingChangesOnlyTrackerClassId() {
        val groups = listOf(0, 0, 1, 2, 2, 2, 1, 1, 2, 1)
        assertEquals(0, TrackerClassMapping.toTrackerClassId(0, groups))
        assertEquals(0, TrackerClassMapping.toTrackerClassId(1, groups))
        assertEquals(1, TrackerClassMapping.toTrackerClassId(2, groups))
        assertEquals(9, TrackerClassMapping.toTrackerClassId(9, null))
    }

    @Test
    fun canonicalMappingRejectsUnknownSourceIds() {
        assertThrows(IllegalArgumentException::class.java) {
            TrackerClassMapping.toTrackerClassId(10, listOf(0, 0, 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            TrackerClassMapping.toTrackerClassId(-1, null)
        }
    }

    @Test
    fun sourceSubclassTransitionsDoNotChangeCanonicalIdentity() {
        val history = TrackClassHistory()
        assertEquals(
            TrackClassMetadata(0, listOf(0)),
            history.observe(trackId = 7, sourceClassId = 0, canonicalClassId = 0),
        )
        assertEquals(
            TrackClassMetadata(0, listOf(0, 1)),
            history.observe(trackId = 7, sourceClassId = 1, canonicalClassId = 0),
        )
        assertEquals(
            TrackClassMetadata(0, listOf(0, 1)),
            history.observe(trackId = 7, sourceClassId = 1, canonicalClassId = 0),
        )
        assertEquals(
            TrackClassMetadata(0, listOf(0, 1, 0)),
            history.observe(trackId = 7, sourceClassId = 0, canonicalClassId = 0),
        )
    }

    @Test
    fun canonicalIdentityCannotChangeAndResetClearsHistory() {
        val history = TrackClassHistory()
        history.observe(trackId = 3, sourceClassId = 0, canonicalClassId = 0)
        assertThrows(IllegalArgumentException::class.java) {
            history.observe(trackId = 3, sourceClassId = 2, canonicalClassId = 1)
        }
        history.clear()
        assertNull(history.get(3))
    }

    @Test
    fun perTrackSourceHistoryIsBounded() {
        val history = TrackClassHistory(maxClassHistoryPerTrack = 3)
        history.observe(trackId = 9, sourceClassId = 0, canonicalClassId = 0)
        history.observe(trackId = 9, sourceClassId = 1, canonicalClassId = 0)
        history.observe(trackId = 9, sourceClassId = 0, canonicalClassId = 0)
        val metadata = history.observe(trackId = 9, sourceClassId = 1, canonicalClassId = 0)
        assertEquals(TrackClassMetadata(0, listOf(1, 0, 1)), metadata)
    }

    @Test
    fun historyCacheIsBounded() {
        val history = TrackClassHistory(maxTracks = 2)
        history.observe(trackId = 1, sourceClassId = 0, canonicalClassId = 0)
        history.observe(trackId = 2, sourceClassId = 1, canonicalClassId = 0)
        history.observe(trackId = 3, sourceClassId = 2, canonicalClassId = 1)
        assertNull(history.get(1))
        assertEquals(TrackClassMetadata(0, listOf(1)), history.get(2))
        assertEquals(TrackClassMetadata(1, listOf(2)), history.get(3))
    }
    @Test
    fun recoveryHitPreservesSourceSubclassWhenGeometryAndScoreIdentifyCandidate() {
        val box = NormalizedBox(0.2f, 0.2f, 0.4f, 0.6f)
        val candidate = Detection(
            classId = 1,
            label = "people",
            confidence = 0.42f,
            box = box,
        )
        assertEquals(
            1,
            matchRecoverySourceClass(
                outputBox = box,
                outputConfidence = 0.42f,
                canonicalClassId = 0,
                recoveryCandidates = listOf(candidate),
                classGroupIds = listOf(0, 0, 1),
            ),
        )
    }

    @Test
    fun recoveryHitDoesNotGuessBetweenAmbiguousSubclassCandidates() {
        val first = Detection(0, "pedestrian", 0.42f, NormalizedBox(0.2f, 0.2f, 0.4f, 0.6f))
        val second = Detection(1, "people", 0.42f, NormalizedBox(0.2f, 0.2f, 0.4f, 0.6f))
        assertEquals(
            null,
            matchRecoverySourceClass(
                outputBox = first.box,
                outputConfidence = 0.42f,
                canonicalClassId = 0,
                recoveryCandidates = listOf(first, second),
                classGroupIds = listOf(0, 0, 1),
            ),
        )
    }

    @Test
    fun recoveryHitRequiresMatchingConfidenceAndCanonicalGroup() {
        val candidate = Detection(
            classId = 1,
            label = "people",
            confidence = 0.7f,
            box = NormalizedBox(0.2f, 0.2f, 0.4f, 0.6f),
        )
        assertEquals(
            null,
            matchRecoverySourceClass(
                outputBox = candidate.box,
                outputConfidence = 0.42f,
                canonicalClassId = 0,
                recoveryCandidates = listOf(candidate),
                classGroupIds = listOf(0, 0, 1),
            ),
        )
    }

}
