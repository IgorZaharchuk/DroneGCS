package ru.dronegcs.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateQuarantineTest {
    private val box = NormalizedBox(0.20f, 0.20f, 0.40f, 0.40f)

    private fun detection(confidence: Float = 0.9f) =
        Detection(classId = 3, label = "car", confidence = confidence, box = box, canonicalClassId = 2)

    private fun coherentFlow(): FloatArray = floatArrayOf(
        80f, 60f, 81f, 60f, 1f,
        90f, 70f, 91f, 70f, 1f,
        100f, 80f, 101f, 80f, 1f,
        110f, 90f, 111f, 90f, 1f,
    )

    @Test
    fun firstObservationIsNeverAdmitted() {
        val gate = CandidateQuarantine()
        val admitted = gate.update(
            timestampNs = 1_000_000_000L,
            sourceWidth = 640,
            sourceHeight = 480,
            detectorExecuted = true,
            detections = listOf(detection()),
            gmcFlowRows = FloatArray(0),
        )
        assertTrue(admitted.isEmpty())
        assertTrue(gate.diagnostics().contains("candidate_quarantine_pending=1"))
    }

    @Test
    fun repeatedDetectionWithCoherentExistingLkIsAdmitted() {
        val gate = CandidateQuarantine()
        gate.update(1_000_000_000L, 640, 480, true, listOf(detection()), FloatArray(0))
        val admitted = gate.update(
            timestampNs = 1_100_000_000L,
            sourceWidth = 640,
            sourceHeight = 480,
            detectorExecuted = true,
            detections = listOf(detection()),
            gmcFlowRows = coherentFlow(),
        )
        assertEquals(1, admitted.size)
        assertEquals(3, admitted.single().classId)
        assertTrue(gate.diagnostics().contains("candidate_quarantine_pending=0"))
    }

    @Test
    fun weakLkRequiresAdditionalIndependentDetectorEvidence() {
        val gate = CandidateQuarantine()
        gate.update(1_000_000_000L, 640, 480, true, listOf(detection()), FloatArray(0))
        assertTrue(gate.update(1_100_000_000L, 640, 480, true, listOf(detection()), FloatArray(0)).isEmpty())
        assertEquals(1, gate.update(1_200_000_000L, 640, 480, true, listOf(detection()), FloatArray(0)).size)
    }

    @Test
    fun nonDetectorFramesAdvanceExistingLkWithoutCreatingVisibleOutput() {
        val gate = CandidateQuarantine()
        gate.update(1_000_000_000L, 640, 480, true, listOf(detection()), FloatArray(0))
        val result = gate.update(
            timestampNs = 1_033_000_000L,
            sourceWidth = 640,
            sourceHeight = 480,
            detectorExecuted = false,
            detections = emptyList(),
            gmcFlowRows = coherentFlow(),
        )
        assertTrue(result.isEmpty())
        assertTrue(gate.diagnostics().contains("candidate_quarantine_pending=1"))
    }

    @Test
    fun alreadyConfirmedTrackDetectionsBypassNewObjectQuarantine() {
        val gate = CandidateQuarantine()
        val admitted = gate.update(
            timestampNs = 1_000_000_000L,
            sourceWidth = 640,
            sourceHeight = 480,
            detectorExecuted = true,
            detections = listOf(detection()),
            gmcFlowRows = FloatArray(0),
            confirmedTracks = listOf(detection()),
        )
        assertEquals(1, admitted.size)
        assertTrue(gate.diagnostics().contains("candidate_quarantine_pending=0"))
    }

    @Test
    fun resetDiscardsPendingCandidatesBetweenScenarios() {
        val gate = CandidateQuarantine()
        gate.update(1_000_000_000L, 640, 480, true, listOf(detection()), FloatArray(0))
        gate.reset()
        assertTrue(gate.diagnostics().contains("candidate_quarantine_pending=0"))
        assertTrue(gate.update(
            1_100_000_000L, 640, 480, true, listOf(detection()), coherentFlow(),
        ).isEmpty())
    }

    @Test
    fun nonMonotonicTimestampStartsANewQuarantineEpoch() {
        val gate = CandidateQuarantine()
        gate.update(2_000_000_000L, 640, 480, true, listOf(detection()), FloatArray(0))
        val admitted = gate.update(
            1_000_000_000L, 640, 480, true, listOf(detection()), coherentFlow(),
        )
        assertTrue(admitted.isEmpty())
        assertTrue(gate.diagnostics().contains("candidate_quarantine_pending=1"))
    }

    @Test
    fun candidateOverflowRemainsBoundedAndRanksByEvidenceNotInputOrder() {
        val gate = CandidateQuarantine(capacity = 2)
        val weak = detection(0.25f).copy(box = NormalizedBox(0.01f, 0.01f, 0.03f, 0.03f))
        val medium = detection(0.50f).copy(box = NormalizedBox(0.10f, 0.10f, 0.12f, 0.12f))
        val strong = detection(0.99f).copy(box = NormalizedBox(0.60f, 0.60f, 0.80f, 0.80f))
        gate.update(1_000_000_000L, 640, 480, true, listOf(weak, medium), FloatArray(0))
        gate.update(1_100_000_000L, 640, 480, true, listOf(strong), FloatArray(0))
        assertTrue(gate.diagnostics().contains("candidate_quarantine_pending=2"))
        assertTrue(gate.diagnostics().contains("candidate_quarantine_overflow=1"))
    }
}
