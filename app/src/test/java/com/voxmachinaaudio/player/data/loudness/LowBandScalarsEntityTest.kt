/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.voxmachinaaudio.player.data.loudness

import com.voxmachinaaudio.player.audio.assay.LowBandScanSeries
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The low-band scan scalars' stored states on [LoudnessMeasurementEntity] (Rite of the Tempered Foundation G1,
 * execution doc §5.2): unmeasured, "measured, no low band" (the sentinel, which resolves to identity), and measured.
 *
 * TA1: [LoudnessMeasurementEntity.lacksLowBandScalars] and [LoudnessMeasurementEntity.measuredWithNoLowBand] over
 * every case the scan can write, and [LoudnessMeasurementEntity.withLowBandScalarsPreservedFrom]'s refusals.
 * TA2: the resolver (G2a) reads these states; an unmeasured row is never taken for a measured one, nor the
 * sentinel for a measurement.
 * TA3: exact; the −90 dBTP threshold is checked on both sides at 0.01 dB.
 */
class LowBandScalarsEntityTest {

    private fun row(
        level: Double? = -6.0,
        corner: Double? = 50.0,
        peak: Double? = -9.0,
        band: Double? = -14.0,
        shelf: DoubleArray? = doubleArrayOf(0.75, 0.625, 0.375, 0.25),
        shaping: Double? = 2.5,
        shapingLoudness: Double? = 0.005,
        scanRate: Int? = 96_000,
        upperPeak: Double? = -12.0,
    ) = LoudnessMeasurementEntity(
        songId = 1L,
        fingerprint = "t|a|1",
        bitDepth = 24,
        sampleRate = 96_000,
        mimeType = "audio/flac",
        fileSize = 10L,
        integratedLufs = -14.0,
        truePeakDbtp = -1.0,
        measuredAtMs = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS,
        provenance = LoudnessProvenance.SCANNED,
        lowBandLevelDb = level,
        lowCornerHz = corner,
        lowPeakDbtp = peak,
        sourceEnvelopePeakDbtp = band,
        scanSampleRateHz = scanRate,
        shelfLowCross = shelf?.get(0),
        shelfLowPower = shelf?.get(1),
        shelfLoudnessCross = shelf?.get(2),
        shelfLoudnessPower = shelf?.get(3),
        emptyBand40Db = -9.0, emptyBand50Db = -2.0, emptyBand63Db = 1.0, emptyBand80Db = 0.5,
        synthBand40Db = -15.0, synthBand50Db = null, synthBand63Db = null, synthBand80Db = null,
        shapingPeakDbtp = shaping,
        bandReferenceDb = if (corner == null) null else -20.0,
        shapingLoudnessCross = if (corner == null) null else 0.02,
        shapingShelfLoudnessCross = if (corner == null) null else 0.01,
        shapingLoudnessPower = shapingLoudness,
        upperPeakDbtp = upperPeak,
        upperLoudnessCross = if (upperPeak == null) null else 0.5,
        upperShelfLoudnessCross = if (upperPeak == null) null else -0.125,
        upperShapingLoudnessCross = if (upperPeak == null) null else -0.0625,
        upperLoudnessPower = if (upperPeak == null) null else 0.4375,
    )

    @Test
    fun `a row without P_low is unmeasured and is not the sentinel`() {
        val r = row(level = null, corner = null, peak = null, band = null, shelf = null, shaping = null)
        assertTrue(r.lacksLowBandScalars())
        assertFalse(r.measuredWithNoLowBand())
    }

    @Test
    fun `a row measured before P_shape joined v41 is unmeasured, not the sentinel (G3a)`() {
        val r = row(shaping = null)
        assertTrue(r.lacksLowBandScalars())
        assertFalse(r.measuredWithNoLowBand())
        assertTrue("an empty gate without P_shape is unmeasured too", row(level = null, corner = null, band = null, shelf = null, shaping = null).lacksLowBandScalars())
    }

    @Test
    fun `a row measured before the shaping's K products joined v41 is unmeasured, not the sentinel (G3b)`() {
        val r = row(shapingLoudness = null)
        assertTrue(r.lacksLowBandScalars())
        assertFalse(r.measuredWithNoLowBand())
        assertFalse("an empty gate has no K products and is still the sentinel", row(level = null, corner = null, band = null, shelf = null, shapingLoudness = null).lacksLowBandScalars())
    }

    /**
     * TA1 (what tested): a row with an admissible corner (each of 50, 63, 80, 100), every other low-band scalar present and
     *   `P_A` ([LoudnessMeasurementEntity.sourceEnvelopePeakDbtp]) NULL lacks the scalars and is not the sentinel; the same row
     *   with an inadmissible corner (20, 25, 31.5, 40, where tier 2 has no `P_A` by design) does not; with `P_A` present it does
     *   not; the bare [lowBandScalarsAbsent] says the same on its eight arguments. A row with an admissible corner and a NULL
     *   `scanSampleRateHz` (tier 2's rate-term key) is absent the same way, and the SQL lane (BackfillWorkListQueryTest) agrees.
     * TA2: a track measured before G3d's divider (or restored from an older backup) is measured once more instead of keeping
     *   its sub-octave withheld for good; a track whose corner has no tier 2 is not measured endlessly for a figure it never has.
     * TA3: the one shared predicate `lowBandScalarsAbsent` (arch.DSP.1(d): a figure absent where the stage needs it is not
     *   measured); the corner set is [TemperedConstants.ADMISSIBLE_CORNERS_HZ], the cornerOf results 20..100.
     */
    @Test
    fun `an admissible corner with no P_A is unmeasured, an inadmissible one or a present P_A is not (G3d)`() {
        for (corner in TemperedConstants.ADMISSIBLE_CORNERS_HZ) {
            val r = row(corner = corner, band = null)
            assertTrue("corner $corner with P_A NULL lacks the scalars", r.lacksLowBandScalars())
            assertFalse("corner $corner: not the sentinel", r.measuredWithNoLowBand())
            assertFalse("corner $corner with P_A present is measured", row(corner = corner, band = -14.0).lacksLowBandScalars())
            assertTrue(lowBandScalarsAbsent(-9.0, corner, 0.375, 2.5, 0.005, null, 96_000, -12.0))
            assertFalse(lowBandScalarsAbsent(-9.0, corner, 0.375, 2.5, 0.005, -14.0, 96_000, -12.0))
        }
        for (corner in doubleArrayOf(20.0, 25.0, 31.5, 40.0)) {
            assertFalse("inadmissible corner $corner has no P_A by design", row(corner = corner, band = null).lacksLowBandScalars())
            assertFalse(lowBandScalarsAbsent(-9.0, corner, 0.375, 2.5, 0.005, null, 96_000, -12.0))
        }
        // The empty gate (no corner) has none either; the other absences still bite whatever P_A says.
        assertFalse(lowBandScalarsAbsent(-9.0, null, null, 2.5, null, null, null, -12.0))
        assertTrue(lowBandScalarsAbsent(null, 63.0, 0.375, 2.5, 0.005, -14.0, 96_000, -12.0))
        assertTrue(lowBandScalarsAbsent(-9.0, 63.0, 0.375, null, 0.005, -14.0, 96_000, -12.0))
    }

    @Test
    fun `an admissible corner with no scan rate is unmeasured, an inadmissible one or a present rate is not`() {
        for (corner in TemperedConstants.ADMISSIBLE_CORNERS_HZ) {
            val r = row(corner = corner, scanRate = null)
            assertTrue("corner $corner with the scan rate NULL lacks the scalars", r.lacksLowBandScalars())
            assertFalse("corner $corner: not the sentinel", r.measuredWithNoLowBand())
            assertFalse("corner $corner with the scan rate present is measured", row(corner = corner, scanRate = 44_100).lacksLowBandScalars())
            assertTrue(lowBandScalarsAbsent(-9.0, corner, 0.375, 2.5, 0.005, -14.0, null, -12.0))
        }
        for (corner in doubleArrayOf(20.0, 25.0, 31.5, 40.0)) {
            assertFalse("inadmissible corner $corner needs no scan rate", row(corner = corner, band = null, scanRate = null).lacksLowBandScalars())
            assertFalse(lowBandScalarsAbsent(-9.0, corner, 0.375, 2.5, 0.005, null, null, -12.0))
        }
        assertFalse("the empty gate needs none", lowBandScalarsAbsent(-9.0, null, null, 2.5, null, null, null, -12.0))
    }

    @Test
    fun `the sentinel is an empty gate or an LP1 peak below -90 dBTP`() {
        assertTrue(row(level = null, corner = null, band = null, shelf = null).measuredWithNoLowBand())
        assertTrue("P_shape alone, with P_low, is an empty gate's measurement", row(level = null, corner = null, band = null, shelf = null).lacksLowBandScalars().not())
        assertFalse("a row measured before the shelf's ratios is unmeasured, not the sentinel", row(shelf = null).measuredWithNoLowBand())
        assertTrue(row(shelf = null).lacksLowBandScalars())
        assertTrue(row(peak = -90.01).measuredWithNoLowBand())
        assertFalse(row(peak = -90.0).measuredWithNoLowBand())
        assertFalse(row().measuredWithNoLowBand())
        assertFalse("an inadmissible tier 2 is still a measurement", row(corner = 31.5, band = null).measuredWithNoLowBand())
    }

    @Test
    fun `preservation refuses a measured target, an unmeasured source and different audio`() {
        val measured = row()
        val bare = row(level = null, corner = null, peak = null, band = null, shelf = null, shaping = null)
        assertSame(measured, measured.withLowBandScalarsPreservedFrom(row(peak = -40.0)))
        assertSame(bare, bare.withLowBandScalarsPreservedFrom(null))
        assertSame(bare, bare.withLowBandScalarsPreservedFrom(bare.copy(songId = 1L)))
        assertSame(bare, bare.withLowBandScalarsPreservedFrom(measured.copy(fingerprint = "other")))
        assertSame(bare, bare.withLowBandScalarsPreservedFrom(measured.copy(bitDepth = 16)))
        assertSame(bare, bare.withLowBandScalarsPreservedFrom(measured.copy(mimeType = "audio/wav")))
        val kept = bare.withLowBandScalarsPreservedFrom(measured.copy(fileSize = 11L))
        assertFalse("a retag (file size only) is the same audio", kept.lacksLowBandScalars())
        assertTrue("every scalar is preserved, the shelf's ratios and G3a's tier inputs included", kept == measured)
    }

    /**
     * TA1 (what tested): the Basshead's Coda G1 clause of [lowBandScalarsAbsent] and its entity wrapper over every row the
     *   scan or a restore can leave, the other seven scalars all present and consistent:
     *   - pre-rite row (scan rate 96 kHz, `upperPeakDbtp` NULL; a device's earlier v41 build, or an archive's): absent;
     *   - post-rite row (the five figures present): not absent;
     *   - low-rate row (6 000 Hz, Nyquist exactly at the corner, then 4 000 and 3 000 Hz below it; `upperPeakDbtp` NULL because
     *     the scan writes none there): NOT absent, so it never re-measures for ever; and 6 001 Hz (Nyquist 3 000.5, above the
     *     corner) with NULL: absent, the boundary on both sides (`LowBandScanSeries.upperBandMeasurable` agrees);
     *   - null-scan-rate row: absent whether the corner is admissible or not (the Fabricator's reading, posed to Juris at the
     *     gate: the rate the scan ran at is unknown, so a missing figure cannot be shown to be the scan's own rule), and not
     *     absent once the peak is present and the corner is inadmissible;
     *   - the empty-gate row (no corner, no level) post-rite (peak present, products NULL by design): measured, the sentinel.
     * TA2: a listener's library is re-measured exactly once for the upper band; a track the scan structurally cannot give a
     *   high-pass peak (a 4 kHz decode) is not decoded again on every Backfill pass.
     * TA3: the shared predicate `lowBandScalarsAbsent` (arch.DSP.1(d): a figure absent where the stage will need it is not
     *   measured; the "never re-measure for ever" half is the campaign's §13 ruling on a file whose Nyquist is at or below the
     *   corner); the 6 000 Hz limit is `2 * TemperedConstants.UPPER_CORNER_HZ`.
     */
    @Test
    fun `the upper-band peak is absent only where the scan could have written one (Coda G1)`() {
        assertEquals("the rate limit is twice the corner", 6_000.0, 2.0 * TemperedConstants.UPPER_CORNER_HZ, 0.0)
        val preRite = row(upperPeak = null)
        assertTrue("pre-rite (96 kHz, no P_high) is not measured", preRite.lacksLowBandScalars())
        assertFalse("it is not the sentinel either", preRite.measuredWithNoLowBand())
        assertFalse("post-rite is measured", row().lacksLowBandScalars())
        for (rate in intArrayOf(6_000, 4_000, 3_000)) {
            val r = row(scanRate = rate, upperPeak = null)
            assertFalse("a $rate Hz scan writes no upper figure and is measured without it", r.lacksLowBandScalars())
            assertFalse("a $rate Hz row is not the sentinel", r.measuredWithNoLowBand())
            assertFalse(LowBandScanSeries.upperBandMeasurable(rate))
        }
        assertTrue("6001 Hz: Nyquist above the corner, a NULL peak is absent", row(scanRate = 6_001, upperPeak = null).lacksLowBandScalars())
        assertTrue(LowBandScanSeries.upperBandMeasurable(6_001))
        assertFalse("6001 Hz with the peak is measured", row(scanRate = 6_001).lacksLowBandScalars())
        assertTrue("a NULL scan rate with a NULL peak is absent (admissible corner)", row(corner = 50.0, scanRate = null, upperPeak = null).lacksLowBandScalars())
        assertTrue("a NULL scan rate with a NULL peak is absent (inadmissible corner)", row(corner = 31.5, band = null, scanRate = null, upperPeak = null).lacksLowBandScalars())
        assertFalse("a NULL scan rate with the peak and an inadmissible corner is measured", row(corner = 31.5, band = null, scanRate = null).lacksLowBandScalars())
        // The bare function, on the same cases (corner 63, rate 96 kHz unless stated), by name.
        fun bare(rate: Int?, upper: Double?) = lowBandScalarsAbsent(
            lowPeakDbtp = -9.0, lowCornerHz = 63.0, shelfLoudnessCross = 0.375, shapingPeakDbtp = 2.5, shapingLoudnessPower = 0.005,
            sourceEnvelopePeakDbtp = -14.0, scanSampleRateHz = rate, upperPeakDbtp = upper,
        )
        assertTrue(bare(96_000, null))
        assertFalse(bare(96_000, -12.0))
        assertFalse(bare(6_000, null))
        assertTrue(bare(6_001, null))
        assertTrue(bare(null, null))
        // The empty gate, post-rite: the peak is measured on every pass; the level scalars and the products are NULL.
        val emptyGate = row(level = null, corner = null, band = null, shelf = null, shapingLoudness = null)
            .copy(upperLoudnessCross = null, upperShelfLoudnessCross = null, upperShapingLoudnessCross = null, upperLoudnessPower = null)
        assertFalse(emptyGate.lacksLowBandScalars())
        assertTrue(emptyGate.measuredWithNoLowBand())
    }

    /**
     * TA1 (what tested): [LoudnessMeasurementEntity.withLowBandScalarsPreservedFrom] copies all five upper-band figures, each
     *   distinct, from a measured source of the same audio onto (a) a bare target and (b) a PRE-RITE target that carries every
     *   older scalar but no upper figure; and refuses a source that lacks them (a pre-rite source over a bare target leaves
     *   the target unchanged).
     * TA2: a writer that cannot measure (the assay harvest, a restore over a live row) must not NULL the upper figures a scan
     *   wrote, nor leave a pre-rite row with half a row of scalars that the predicate then calls unmeasured for ever.
     * TA3: the preservation contract of [lacksLowBandScalars] (INV-14: a standing predicate, never a flag); exact equality.
     */
    @Test
    fun `preservation carries the five upper-band figures, onto a bare and onto a pre-rite target`() {
        val source = row().copy(
            upperPeakDbtp = -11.5, upperLoudnessCross = 0.5, upperShelfLoudnessCross = -0.125,
            upperShapingLoudnessCross = -0.0625, upperLoudnessPower = 0.4375,
        )
        val bare = row(level = null, corner = null, peak = null, band = null, shelf = null, shaping = null, upperPeak = null)
        val kept = bare.withLowBandScalarsPreservedFrom(source)
        assertEquals(-11.5, kept.upperPeakDbtp!!, 0.0)
        assertEquals(0.5, kept.upperLoudnessCross!!, 0.0)
        assertEquals(-0.125, kept.upperShelfLoudnessCross!!, 0.0)
        assertEquals(-0.0625, kept.upperShapingLoudnessCross!!, 0.0)
        assertEquals(0.4375, kept.upperLoudnessPower!!, 0.0)
        assertFalse(kept.lacksLowBandScalars())

        val preRite = row(upperPeak = null, peak = -20.0)
        assertTrue(preRite.lacksLowBandScalars())
        val upgraded = preRite.withLowBandScalarsPreservedFrom(source)
        assertEquals("a pre-rite target takes the source's whole set", source.upperPeakDbtp, upgraded.upperPeakDbtp)
        assertEquals(source.lowPeakDbtp, upgraded.lowPeakDbtp)
        assertEquals(source.upperLoudnessPower, upgraded.upperLoudnessPower)
        assertFalse(upgraded.lacksLowBandScalars())

        assertSame("a pre-rite source is no source", bare, bare.withLowBandScalarsPreservedFrom(row(upperPeak = null)))
    }
}
