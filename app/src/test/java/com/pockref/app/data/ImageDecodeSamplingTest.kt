package com.pockref.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageDecodeSamplingTest {
    @Test
    fun wideAndTallImagesUseLongEdgeForLodSampling() {
        assertEquals(2, ImageDecodePolicy.calculateSampleSize(7756, 3376, 2048, 32))
        assertEquals(2, ImageDecodePolicy.calculateSampleSize(3376, 7756, 2048, 32))
    }

    @Test
    fun extremeAspectRatiosStillDownsampleThumbnails() {
        assertEquals(32, ImageDecodePolicy.calculateSampleSize(8192, 1, 256, 32))
        assertEquals(32, ImageDecodePolicy.calculateSampleSize(1, 8192, 256, 32))
        assertEquals(16, ImageDecodePolicy.calculateSampleSize(4096, 64, 256, 32))
    }

    @Test
    fun smallImagesKeepTheirSourceResolution() {
        assertEquals(1, ImageDecodePolicy.calculateSampleSize(120, 80, 256, 32))
        assertEquals(1, ImageDecodePolicy.calculateSampleSize(80, 120, 256, 32))
        assertEquals(1, ImageDecodePolicy.calculateSampleSize(1, 1, 1, 32))
    }

    @Test
    fun originalResolutionAndLargerTargetsUseSampleOne() {
        assertEquals(1, ImageDecodePolicy.calculateSampleSize(7756, 3376, 7756, 32))
        assertEquals(1, ImageDecodePolicy.calculateSampleSize(3376, 7756, 7756, 32))
        assertEquals(1, ImageDecodePolicy.calculateSampleSize(7756, 3376, 8192, 32))
    }

    @Test
    fun nonPowerOfTwoSourceSizesPreserveTargetDetail() {
        assertEquals(2, ImageDecodePolicy.calculateSampleSize(1000, 333, 256, 32))
        assertEquals(2, ImageDecodePolicy.calculateSampleSize(1023, 63, 256, 32))
        assertEquals(4, ImageDecodePolicy.calculateSampleSize(1024, 63, 256, 32))
        assertEquals(4, ImageDecodePolicy.calculateSampleSize(1025, 63, 256, 32))
        assertEquals(2, ImageDecodePolicy.calculateSampleSize(1024, 63, 257, 32))
    }

    @Test
    fun maximumSampleSizeBoundsVeryLargeSources() {
        assertEquals(32, ImageDecodePolicy.calculateSampleSize(65536, 16, 256, 32))
        assertEquals(32, ImageDecodePolicy.calculateSampleSize(Int.MAX_VALUE, 1, 256, 32))
        assertEquals(1, ImageDecodePolicy.calculateSampleSize(8192, 1, 256, 1))
    }

    @Test
    fun nonPowerOfTwoSampleLimitRoundsDownToPowerOfTwo() {
        assertEquals(16, ImageDecodePolicy.calculateSampleSize(16384, 32, 128, 24))
        assertEquals(2, ImageDecodePolicy.calculateSampleSize(16384, 32, 128, 3))
    }

    @Test
    fun sampleDoublingAvoidsIntegerOverflow() {
        assertEquals(
            1 shl 30,
            ImageDecodePolicy.calculateSampleSize(Int.MAX_VALUE, 1, 1, Int.MAX_VALUE),
        )
    }

    @Test
    fun samplingChoosesLargestAllowedPowerOfTwoWithEnoughDetail() {
        val sourceSizes = listOf(1, 255, 256, 257, 1023, 1024, 1025, 7756, 65536)
        val targetSizes = listOf(1, 128, 256, 257, 2048, 7756)
        val sampleLimits = listOf(1, 3, 16, 24, 32)
        for (longEdge in sourceSizes) {
            for (target in targetSizes) {
                for (limit in sampleLimits) {
                    val sample = ImageDecodePolicy.calculateSampleSize(longEdge, 1, target, limit)
                    val context = "source=$longEdge target=$target limit=$limit sample=$sample"
                    assertTrue(context, sample in 1..limit)
                    assertEquals(context, 0, sample and (sample - 1))
                    assertTrue(context, longEdge / sample >= minOf(longEdge, target))
                    assertTrue(context, sample * 2 > limit || longEdge / (sample * 2) < target)
                }
            }
        }
    }
}
