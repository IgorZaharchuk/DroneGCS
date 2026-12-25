package ru.dronegcs.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoColorMetadataTest {
    @Test
    fun mapsBt709UvcColorMatchingDescriptor() {
        val metadata = VideoColorMetadata.fromUvcColorMatching(
            primaries = 1,
            transfer = 1,
            matrix = 1,
        )
        assertEquals(VideoColorMetadata.BT709, metadata.standard)
        assertFalse(metadata.fullRange)
        assertTrue(metadata.source.contains("range_assumed_limited"))
    }

    @Test
    fun mapsSmpte170mUvcColorMatchingDescriptorToBt601() {
        val metadata = VideoColorMetadata.fromUvcColorMatching(
            primaries = 6,
            transfer = 6,
            matrix = 6,
        )
        assertEquals(VideoColorMetadata.BT601, metadata.standard)
        assertFalse(metadata.fullRange)
    }

    @Test
    fun rejectsBt4706SystemBgInsteadOfTreatingItAsBt601() {
        val metadata = VideoColorMetadata.fromUvcColorMatching(
            primaries = 5,
            transfer = 5,
            matrix = 5,
        )
        assertEquals(VideoColorMetadata.UNSUPPORTED, metadata.standard)
    }

    @Test
    fun rejectsPqTransferInsteadOfTreatingItAsSdr() {
        val metadata = VideoColorMetadata.fromUvcColorMatching(
            primaries = 1,
            transfer = 16,
            matrix = 1,
        )
        assertEquals(VideoColorMetadata.UNSUPPORTED, metadata.standard)
    }

    @Test
    fun rejectsInconsistentPrimariesAndMatrix() {
        val metadata = VideoColorMetadata.fromUvcColorMatching(
            primaries = 6,
            transfer = 1,
            matrix = 1,
        )
        assertEquals(VideoColorMetadata.UNSUPPORTED, metadata.standard)
    }

    @Test
    fun missingDescriptorUsesExplicitFallback() {
        val metadata = VideoColorMetadata.fromUvcColorMatching(-1, -1, -1)
        assertEquals(VideoColorMetadata.BT601, metadata.standard)
        assertFalse(metadata.fullRange)
        assertTrue(metadata.source.contains("descriptor_unavailable"))
    }
}
