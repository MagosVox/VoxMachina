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

import com.voxmachinaaudio.player.data.db.SongEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Released Measure G2, I17: the one measurement-row builder floors the stamp at the newest cutoff, and
 * every writer uses it. Pure JVM; the clock is the injected `nowMs`.
 *
 * TA1: the builder is called with a clock behind each cutoff, at the cutoff, and ahead of it; then the four writer
 *      sources are read with comments blanked.
 * TA2: a device whose clock is behind a cutoff cannot measure a track and have it read stale on the next pass (an
 *      endless re-measure loop); a correct clock's stamp is unchanged.
 * TA3: I17; campaign section 6c G2 item 5.
 */
class MeasurementRowForTest {

    private fun song(isDsd: Boolean = false) = SongEntity(
        id = 9L, title = "T", artist = "A", album = "Al", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/9", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "/storage/x/9", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = if (isDsd) "audio/dsf" else "audio/flac", fileSize = 40_000_000L,
    )

    private fun row(nowMs: Long, isDsd: Boolean = false) = measurementRowFor(
        song = song(isDsd), integratedLufs = -18.0, truePeakDbtp = -1.0,
        provenance = LoudnessProvenance.SCANNED, lowBand = null, nowMs = nowMs,
    )

    @Test
    fun `the newest cutoff is the latest of the stale cutoffs`() {
        assertEquals(
            maxOf(LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS, LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS),
            LoudnessMeasurementEntity.NEWEST_CUTOFF_MS,
        )
    }

    // TA1: nowMs far behind, one ms behind, and exactly at the newest cutoff; asserts the row is not stale in any
    //      predicate (carriesSamplePeak, predatesDsdDecimator, needsRemeasure for PCM and DSD) and the stamp is the cutoff.
    @Test
    fun `a clock behind the cutoffs yields a row that is not stale`() {
        val cutoff = LoudnessMeasurementEntity.NEWEST_CUTOFF_MS
        for (now in listOf(0L, 1_000L, LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS - 1L, cutoff - 1L, cutoff)) {
            val r = row(now)
            assertEquals("stamp floored (now=$now)", cutoff, r.measuredAtMs)
            assertFalse(r.carriesSamplePeak())
            assertFalse(r.predatesDsdDecimator())
            assertFalse(r.needsRemeasure(remeasureLowBand = false, remeasureTempo = false) { true })
            assertFalse(r.needsRemeasure(remeasureLowBand = false, remeasureTempo = false) { false })
        }
    }

    // TA1: a stale-stamped row (the control: what an unfloored writer would have produced) is stale, so the
    //      predicates above are not constants.
    @Test
    fun `positive control - an unfloored stamp behind the cutoff reads stale`() {
        val unfloored = row(LoudnessMeasurementEntity.NEWEST_CUTOFF_MS).copy(measuredAtMs = 1_000L)
        assertTrue(unfloored.carriesSamplePeak())
        assertTrue(unfloored.predatesDsdDecimator())
        assertTrue(unfloored.needsRemeasure(remeasureLowBand = false, remeasureTempo = false) { true })
    }

    @Test
    fun `a current clock keeps nowMs`() {
        val now = LoudnessMeasurementEntity.NEWEST_CUTOFF_MS + 123_456_789L
        assertEquals(now, row(now).measuredAtMs)
    }

    @Test
    fun `the row carries the song's identity, the figures and the provenance`() {
        val r = measurementRowFor(
            song = song(), integratedLufs = -17.5, truePeakDbtp = -0.5,
            provenance = LoudnessProvenance.RESTORED, nowMs = LoudnessMeasurementEntity.NEWEST_CUTOFF_MS,
        )
        assertEquals(9L, r.songId)
        assertEquals(-17.5, r.integratedLufs, 0.0)
        assertEquals(-0.5, r.truePeakDbtp, 0.0)
        assertEquals(LoudnessProvenance.RESTORED, r.provenance)
        assertEquals(16, r.bitDepth)
        assertEquals(44_100, r.sampleRate)
        assertEquals("audio/flac", r.mimeType)
        assertEquals(40_000_000L, r.fileSize)
        assertEquals(null, r.lowBandLevelDb)
    }

    /**
     * TA1 (what tested): [measurementRowFor] given a scan result with every low-band figure present, each distinct, copies
     *   all five upper-band figures (`P_high` and its four K products, the Basshead's Coda G1) onto the row under the
     *   column of the same name; with no scan (`lowBand = null`) all five are NULL.
     * TA2 (user-observable): a track measured by any of the four writers carries its upper-band figures; a field dropped
     *   here would store NULL, `lacksLowBandScalars()` would hold for every scanned track above the rate limit, and Backfill
     *   would re-decode the whole library on every pass without ever clearing it.
     * TA3 (semantics): the one-builder law of Rite of the Released Measure G2, I17, and the shared predicate
     *   `lowBandScalarsAbsent` (Coda G1); distinct values catch a transposition, not only an omission.
     */
    @Test
    fun `the builder carries the five upper-band figures and a null scan carries none`() {
        val scan = com.voxmachinaaudio.player.audio.assay.LowBandScanSeries.LowBandScalars(
            lowBandLevelDb = -4.5, cornerHz = 50.0, lowPeakDbtp = -7.25, sourceEnvelopePeakDbtp = -14.0, scanSampleRateHz = 44_100,
            shelfLowCross = 0.75, shelfLowPower = 0.625, shelfLoudnessCross = 0.375, shelfLoudnessPower = 0.25,
            shapingPeakDbtp = 2.5, bandReferenceDb = -21.0, shapingLoudnessCross = 0.02, shapingShelfLoudnessCross = 0.01,
            shapingLoudnessPower = 0.005,
            upperPeakDbtp = -11.5, upperLoudnessCross = 0.5, upperShelfLoudnessCross = -0.125, upperShapingLoudnessCross = -0.0625,
            upperLoudnessPower = 0.4375,
        )
        val r = measurementRowFor(
            song = song(), integratedLufs = -18.0, truePeakDbtp = -1.0, provenance = LoudnessProvenance.SCANNED,
            lowBand = scan, nowMs = LoudnessMeasurementEntity.NEWEST_CUTOFF_MS,
        )
        assertEquals(-11.5, r.upperPeakDbtp!!, 0.0)
        assertEquals(0.5, r.upperLoudnessCross!!, 0.0)
        assertEquals(-0.125, r.upperShelfLoudnessCross!!, 0.0)
        assertEquals(-0.0625, r.upperShapingLoudnessCross!!, 0.0)
        assertEquals(0.4375, r.upperLoudnessPower!!, 0.0)
        assertFalse("a fully scanned row is measured", r.lacksLowBandScalars())
        val bare = row(LoudnessMeasurementEntity.NEWEST_CUTOFF_MS)
        assertEquals(null, bare.upperPeakDbtp)
        assertEquals(null, bare.upperLoudnessCross)
        assertEquals(null, bare.upperShelfLoudnessCross)
        assertEquals(null, bare.upperShapingLoudnessCross)
        assertEquals(null, bare.upperLoudnessPower)
    }

    // TA1: STRUCTURAL: reads the four writers' sources with comment lines removed; asserts each calls
    //      `measurementRowFor(` and none constructs `LoudnessMeasurementEntity(` itself. A planted-source control
    //      proves the regexes accept a call and reject a direct construction.
    // TA2: no writer can drift back to stamping the raw wall clock.
    // TA3: I17 ("every writer's row"); the I7 source-grep idiom. LoudnessArchiveIo is deliberately excluded (it keeps
    //      the archived stamp).
    @Test
    fun `all four writers build their row through measurementRowFor`() {
        val call = Regex("""\bmeasurementRowFor\s*\(""")
        val direct = Regex("""(?<![\w.])LoudnessMeasurementEntity\s*\(""")
        assertTrue(call.containsMatchIn("measurementRowFor(song = s)"))
        assertTrue(direct.containsMatchIn("upsert(LoudnessMeasurementEntity(songId = 1))"))
        assertFalse(direct.containsMatchIn("measurementRowFor(song = s)"))

        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val base = "com/voxmachinaaudio/player/data"
        val writers = listOf(
            "$base/loudness/scan/BackfillWorker.kt",
            "$base/loudness/scan/QueueDomainScanner.kt",
            "$base/loudness/scan/AssayHarvest.kt",
            "$base/enrichment/EnrichmentFingerprintWorker.kt",
        )
        for (path in writers) {
            val code = File(root, path).readLines()
                .filterNot { it.trimStart().let { t -> t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") } }
                .joinToString("\n")
            assertTrue("$path calls measurementRowFor", call.containsMatchIn(code))
            assertFalse("$path must not construct a row itself", direct.containsMatchIn(code))
        }
    }
}
