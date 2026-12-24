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

import com.voxmachinaaudio.player.audio.assay.BeatGrid
import com.voxmachinaaudio.player.audio.assay.TempoGrid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tempo column on [LoudnessMeasurementEntity]: NULL means never tried, any stored grid, "no beat" included, means
 * tried.
 */
class TempoColumnEntityTest {

    private fun row(lowPeak: Double? = null) = LoudnessMeasurementEntity(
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
        lowPeakDbtp = lowPeak,
        lowCornerHz = null,
        shapingPeakDbtp = lowPeak,
        upperPeakDbtp = lowPeak,
    )

    /**
     * TA1: `lacksTempo` over a new row, a row holding "no beat" and a row holding a beat.
     * TA2: a track already tried, one without a beat included, is never decoded again for tempo.
     * TA3: local contract: NULL is never tried.
     */
    @Test
    fun `only a never-tried row lacks tempo`() {
        assertTrue(row().lacksTempo())
        assertNull(row().tempoGrid)
        assertFalse(row().copy(tempoGrid = noTempo).lacksTempo())
        assertFalse(row().copy(tempoGrid = foundTempo).lacksTempo())
    }

    /**
     * TA1: two rows holding equal grids built separately, and two holding different grids.
     * TA2: an unchanged measurement is not treated as changed because it was read twice.
     * TA3: local contract: rows compare their grid by content, and equal rows hash alike.
     */
    @Test
    fun `rows compare their grid by content`() {
        assertEquals(row().copy(tempoGrid = foundTempo), row().copy(tempoGrid = foundTempo))
        assertEquals(row().copy(tempoGrid = foundTempo).hashCode(), row().copy(tempoGrid = foundTempo).hashCode())
        assertNotEquals(row().copy(tempoGrid = foundTempo), row().copy(tempoGrid = noTempo))
    }

    /**
     * TA1: `withTempoPreservedFrom` with the low-band columns absent and present on the incoming row and on the
     *   source, for a source with a beat and one without, over the same audio (identical, and file size changed).
     * TA2: restoring an archive or running an assay keeps the tempo already found for the same song, including
     *   "none", so it is not measured again.
     * TA3: local contract: the tempo preserve rule does not depend on the low-band state.
     */
    @Test
    fun `tempo is preserved for the same audio whatever the low-band columns hold`() {
        for (incomingLow in listOf(null, -9.0)) for (sourceLow in listOf(null, -9.0)) for (tempo in listOf(foundTempo, noTempo)) {
            val source = row(sourceLow).copy(tempoGrid = tempo)
            for (size in listOf(10L, 11L)) {
                val kept = row(incomingLow).copy(fileSize = size).withTempoPreservedFrom(source)
                val label = "incoming low=$incomingLow source low=$sourceLow size=$size"
                assertEquals(label, tempo, kept.tempoGrid)
                assertEquals("$label: low-band columns are not this rule's business", incomingLow, kept.lowPeakDbtp)
                assertEquals(label, size, kept.fileSize)
            }
        }
    }

    /**
     * TA1: `withTempoPreservedFrom` with a source differing in fingerprint, bit depth, sample rate or MIME type, with
     *   the low-band columns absent and present, and with no source.
     * TA2: a replaced file never inherits the old file's beat positions.
     * TA3: local contract: the same anchor columns the low-band preserve rule compares.
     */
    @Test
    fun `tempo is dropped for different audio`() {
        for (low in listOf(null, -9.0)) {
            val incoming = row(low)
            val source = row(low).copy(tempoGrid = foundTempo)
            val others = listOf(
                source.copy(fingerprint = "other"),
                source.copy(bitDepth = 16),
                source.copy(sampleRate = 44_100),
                source.copy(mimeType = "audio/wav"),
            )
            for (other in others) assertTrue("low=$low $other", incoming.withTempoPreservedFrom(other).lacksTempo())
        }
        assertEquals(row(), row().withTempoPreservedFrom(null))
    }

    /** One grid per place a beat can sit: the head only, the tail only, one block only. */
    private val partGrids = listOf(
        TempoGrid(foundTempo.head, BeatGrid.NONE, 0.0, 0.0, emptyList()),
        TempoGrid(BeatGrid.NONE, foundTempo.tail, 0.0, 0.0, emptyList()),
        TempoGrid(BeatGrid.NONE, BeatGrid.NONE, 24.0, 12.0, listOf(BeatGrid.NONE, foundTempo.head)),
    )

    /**
     * TA1: an incoming row holding "no beat", preserved from a row of the same audio (identical, and file size
     *   changed) whose beat sits at both ends, at the head only, at the tail only or in one block only; then from a
     *   row differing in fingerprint, bit depth, sample rate or MIME type.
     * TA2: a later decode that goes wrong never costs a song the beats already found; a replaced file does.
     * TA3: local contract: the same audio gives the same estimate, so an empty grid over a real one is a fault.
     */
    @Test
    fun `a grid with no beat never replaces one with a beat for the same audio`() {
        val incoming = row().copy(tempoGrid = noTempo)
        for (grid in partGrids + foundTempo) {
            val source = row().copy(tempoGrid = grid)
            assertEquals("$grid", grid, incoming.withTempoPreservedFrom(source).tempoGrid)
            assertEquals("$grid", grid, incoming.copy(fileSize = 11L).withTempoPreservedFrom(source).tempoGrid)
            for (other in listOf(
                source.copy(fingerprint = "other"),
                source.copy(bitDepth = 16),
                source.copy(sampleRate = 44_100),
                source.copy(mimeType = "audio/wav"),
            )) assertEquals("$grid $other", noTempo, incoming.withTempoPreservedFrom(other).tempoGrid)
        }
    }

    /**
     * TA1: an incoming row carrying a beat at both ends, at the head only, at the tail only or in one block only,
     *   preserved from a row of the same audio with another beat.
     * TA2: a fresh measurement that found a beat is never overwritten by an older one.
     * TA3: local contract: any beat anywhere makes the incoming grid the one kept.
     */
    @Test
    fun `a new grid with any beat replaces the stored one`() {
        val stored = row().copy(tempoGrid = TempoGrid(BeatGrid(0.25, 0.0), BeatGrid(0.25, 0.0), 0.0, 0.0, emptyList()))
        for (grid in partGrids + foundTempo) {
            assertEquals("$grid", grid, row().copy(tempoGrid = grid).withTempoPreservedFrom(stored).tempoGrid)
        }
    }
}
