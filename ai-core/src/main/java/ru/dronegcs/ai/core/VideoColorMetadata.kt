package ru.dronegcs.ai.core

import android.hardware.DataSpace
import android.media.MediaFormat
import android.os.Build

/**
 * Color metadata understood by the current 8-bit YUV presentation shader.
 * BT.2020/HDR and unspecified metadata are deliberately not mislabeled as BT.709.
 */
data class VideoColorMetadata(
    val standard: Int,
    val fullRange: Boolean,
    val source: String,
) {
    companion object {
        const val BT601 = 0
        const val BT709 = 1
        const val UNSUPPORTED = 2

        fun fromAndroidDataSpace(dataSpace: Int, fallbackSource: String): VideoColorMetadata {
            if (Build.VERSION.SDK_INT < 33 || dataSpace == 0) {
                return fallback(fallbackSource)
            }
            val standard = DataSpace.getStandard(dataSpace)
            val range = DataSpace.getRange(dataSpace)
            val mappedStandard = when (standard) {
                DataSpace.STANDARD_BT709 -> BT709
                DataSpace.STANDARD_BT601_625, DataSpace.STANDARD_BT601_525 -> BT601
                DataSpace.STANDARD_UNSPECIFIED -> null
                else -> UNSUPPORTED
            }
            val mappedRange = when (range) {
                DataSpace.RANGE_FULL -> true
                DataSpace.RANGE_LIMITED -> false
                else -> null
            }
            val transfer = DataSpace.getTransfer(dataSpace)
            val transferUnsupported = transfer != DataSpace.TRANSFER_UNSPECIFIED &&
                transfer != DataSpace.TRANSFER_SMPTE_170M && transfer != DataSpace.TRANSFER_SRGB
            if (mappedStandard == null && mappedRange == null && !transferUnsupported) return fallback(fallbackSource)
            val unsupported = mappedStandard == UNSUPPORTED || transferUnsupported
            return VideoColorMetadata(
                standard = if (unsupported) UNSUPPORTED else mappedStandard ?: BT601,
                fullRange = mappedRange ?: false,
                source = when {
                    unsupported -> "android_dataspace_unsupported_standard_or_transfer"
                    mappedStandard != null && mappedRange != null -> "android_dataspace"
                    else -> "android_dataspace_partial_with_bt601_limited_fallback"
                },
            )
        }

        fun fromMediaFormat(format: MediaFormat): VideoColorMetadata {
            val standardValue = if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else null
            val rangeValue = if (format.containsKey(MediaFormat.KEY_COLOR_RANGE)) format.getInteger(MediaFormat.KEY_COLOR_RANGE) else null
            val standard = when (standardValue) {
                MediaFormat.COLOR_STANDARD_BT709 -> BT709
                MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC -> BT601
                null, 0 -> null
                else -> UNSUPPORTED
            }
            val fullRange = when (rangeValue) {
                MediaFormat.COLOR_RANGE_FULL -> true
                MediaFormat.COLOR_RANGE_LIMITED -> false
                else -> null
            }
            val transferValue = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
            } else null
            val transferUnsupported = transferValue != null && transferValue != 0 &&
                transferValue != MediaFormat.COLOR_TRANSFER_SDR_VIDEO
            if (standard == null && fullRange == null && !transferUnsupported) {
                return fallback("media_format_color_metadata_unavailable")
            }
            val unsupported = standard == UNSUPPORTED || transferUnsupported
            return VideoColorMetadata(
                standard = if (unsupported) UNSUPPORTED else standard ?: BT601,
                fullRange = fullRange ?: false,
                source = when {
                    unsupported -> "media_format_unsupported_standard_or_transfer"
                    standard != null && fullRange != null -> "media_format"
                    else -> "media_format_partial_with_bt601_limited_fallback"
                },
            )
        }

        fun fallback(source: String): VideoColorMetadata =
            VideoColorMetadata(BT601, false, source)
    }
}
