package com.cineraw.app.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EncoderVariantsTest {
    private val vbr = EncoderVariants.VBR
    private val cbr = EncoderVariants.CBR
    private val cq = EncoderVariants.CQ
    private val unset = EncoderVariants.UNSET

    @Test
    fun vbrIsTriedFirstAtFullBitrate() {
        val v = EncoderVariants.build(setOf(vbr, cbr), 0)
        assertEquals(EncoderVariant(vbr, unset, 100), v.first())
    }

    @Test
    fun everyFullBitrateVariantComesBeforeAnyLowerBitrate() {
        val v = EncoderVariants.build(setOf(vbr, cbr, cq), 153)
        val firstLower = v.indexOfFirst { it.bitratePercent == 60 }
        assertTrue(firstLower > 0)
        assertTrue(v.take(firstLower).all { it.bitratePercent == 100 })
        assertTrue(v.drop(firstLower).all { it.bitratePercent == 60 })
    }

    @Test
    fun unsetIsAlwaysTried() {
        val v = EncoderVariants.build(emptySet(), 0)
        assertEquals(listOf(EncoderVariant(unset, unset, 100), EncoderVariant(unset, unset, 60)), v)
    }

    @Test
    fun unsupportedModesAreNeverRequested() {
        val v = EncoderVariants.build(setOf(cbr), 0)
        assertFalse(v.any { it.bitrateMode == vbr })
        assertTrue(v.any { it.bitrateMode == cbr })
    }

    @Test
    fun levelIsRequestedOnlyWhenTheEncoderReportsOne() {
        assertTrue(EncoderVariants.build(setOf(vbr), 0).none { it.level > 0 })
        val withLevel = EncoderVariants.build(setOf(vbr), 153)
        assertEquals(153, withLevel.first().level)
        assertTrue(withLevel.any { it.level == unset })
    }

    @Test
    fun variantsAreNotRepeated() {
        val v = EncoderVariants.build(setOf(vbr, cbr, cq), 153)
        assertEquals(v.size, v.distinct().size)
    }

    @Test
    fun scaledBitrateKeepsTheFullRateAndNeverGoesBelowTheLowerLimit() {
        assertEquals(100_000_000, EncoderVariants.scaledBitrate(100_000_000, 100, 10_000_000))
        assertEquals(60_000_000, EncoderVariants.scaledBitrate(100_000_000, 60, 10_000_000))
        assertEquals(10_000_000, EncoderVariants.scaledBitrate(12_000_000, 60, 10_000_000))
    }
}
