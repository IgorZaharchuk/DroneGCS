package ru.dronegcs.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateQuarantineTest {
    private val box = NormalizedBox(0.20f, 0.20f, 0.40f, 0.40f)

    private fun detection(confidence: Float = 0.9f, candidateBox: NormalizedBox = box) =
        Detection(classId = 3, label = "car", confidence = confidence, box = candidateBox, canonicalClassId = 2)

    @Test
    fun candidateRequiresThreeMatchingDetectorObservations() {
        val gate = CandidateQuarantine()
        assertTrue(gate.update(1_000_000_000L, true, listOf(detection())).isEmpty())
        assertTrue(gate.update(1_010_000_000L, true, listOf(detection())).isEmpty())
        val admitted = gate.update(1_020_000_000L, true, listOf(detection()))
        assertEquals(1, admitted.size)
        assertEquals(3, admitted.single().classId)
        assertTrue(gate.diagnostics().contains("candidate_quarantine_pending=0"))
    }

    @Test
    fun stationaryCandidateConfirmsByObservationCountWithoutFlowEvidence() {
        val gate = CandidateQuarantine()
        gate.update(1_000_000_000L, true, listOf(detection()))
        assertTrue(gate.update(1_010_000_000L, true, listOf(detection())).isEmpty())
        val admitted = gate.update(1_020_000_000L, true, listOf(detection()))
        assertEquals(1, admitted.size)
    }

    @Test
    fun oneFrameDetectionNeverBecomesVisible() {
        val gate = CandidateQuarantine()
        assertTrue(gate.update(1_000_000_000L, true, listOf(detection())).isEmpty())
        gate.update(1_100_000_000L, false, emptyList())
        gate.update(1_200_000_000L, false, emptyList())
        gate.update(1_500_000_001L, false, emptyList())
        assertTrue(gate.diagnostics().contains("candidate_quarantine_pending=1"))
        assertTrue(gate.diagnostics().contains("candidate_quarantine_rejected=0"))
    }

    @Test
    fun longGapDoesNotErasePriorObservationButThreeMatchesAreStillRequired() {
        val gate = CandidateQuarantine()
        gate.update(1_000_000_000L, true, listOf(detection()))
        assertTrue(gate.update(1_600_000_001L, true, listOf(detection())).isEmpty())
        assertEquals(1, gate.update(9_000_000_000L, true, listOf(detection())).size)
        assertTrue(gate.diagnostics().contains("candidate_quarantine_required_observations=3"))
    }

    @Test
    fun skippedDetectorFramesDoNotCreateOrConfirmCandidates() {
        val gate = CandidateQuarantine()
        gate.update(1_000_000_000L, true, listOf(detection()))
        assertTrue(gate.update(1_100_000_000L, false, emptyList()).isEmpty())
        assertTrue(gate.update(1_200_000_000L, false, emptyList()).isEmpty())
        assertTrue(gate.update(1_300_000_000L, true, listOf(detection())).isEmpty())
        assertEquals(1, gate.update(1_400_000_000L, true, listOf(detection())).size)
    }

    @Test
    fun alreadyConfirmedTrackDetectionsBypassNewObjectDebounce() {
        val gate = CandidateQuarantine()
        val admitted = gate.update(
            timestampNs = 1_000_000_000L,
            detectorExecuted = true,
            detections = listOf(detection()),
            confirmedTracks = listOf(detection()),
        )
        assertEquals(1, admitted.size)
        assertTrue(gate.diagnostics().contains("candidate_quarantine_pending=0"))
    }

    @Test
    fun resetDiscardsPendingCandidatesBetweenScenarios() {
        val gate = CandidateQuarantine()
        gate.update(1_000_000_000L, true, listOf(detection()))
        gate.reset()
        assertTrue(gate.diagnostics().contains("candidate_quarantine_pending=0"))
        assertTrue(gate.update(1_100_000_000L, true, listOf(detection())).isEmpty())
    }

    @Test
    fun nonMonotonicTimestampStartsANewDebounceEpoch() {
        val gate = CandidateQuarantine()
        gate.update(2_000_000_000L, true, listOf(detection()))
        val admitted = gate.update(1_120_000_000L, true, listOf(detection()))
        assertTrue(admitted.isEmpty())
        assertTrue(gate.diagnostics().contains("candidate_quarantine_pending=1"))
    }

    @Test
    fun candidateOverflowRemainsBoundedAndRanksByEvidenceNotInputOrder() {
        val gate = CandidateQuarantine(capacity = 2)
        val weak = detection(0.25f, NormalizedBox(0.01f, 0.01f, 0.03f, 0.03f))
        val medium = detection(0.50f, NormalizedBox(0.10f, 0.10f, 0.12f, 0.12f))
        val strong = detection(0.99f, NormalizedBox(0.60f, 0.60f, 0.80f, 0.80f))
        gate.update(1_000_000_000L, true, listOf(weak, medium))
        gate.update(1_100_000_000L, true, listOf(strong))
        assertTrue(gate.diagnostics().contains("candidate_quarantine_pending=2"))
        assertTrue(gate.diagnostics().contains("candidate_quarantine_overflow=1"))
    }
}
