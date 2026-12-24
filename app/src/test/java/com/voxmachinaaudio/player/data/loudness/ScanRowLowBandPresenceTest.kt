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

import com.voxmachinaaudio.player.audio.assay.LoudnessAccumulator
import com.voxmachinaaudio.player.data.db.SongEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * The preserving upsert fills a row's low-band scalars from the row it replaces only when the new row lacks them. A
 * scan's own row must therefore never count as lacking them, whatever the audio, or a re-measure would keep the old
 * figures.
 */
class ScanRowLowBandPresenceTest {

    private val song = SongEntity(
        id = 1L, title = "T", artist = "A", album = "B", albumId = 0L, durationMs = 3_000L, uri = "content://stub/1",
        albumArtUri = null, embeddedArtPath = null, artResolved = false, canonicalLocation = "loc/1", dateAdded = 0L,
        bitDepth = 16, sampleRate = 44_100, dateModified = 0L, mimeType = "audio/flac", fileSize = 1_000L,
    )

    private class Signal(val name: String, val frames: (rate: Int) -> Int, val sample: (seconds: Double) -> Double)

    private fun tone(hz: Double, amplitude: Double, seconds: Double) = amplitude * sin(2 * PI * hz * seconds)

    private val signals = listOf(
        Signal("programme", { it * 3 }) { tone(55.0, 0.3, it) + tone(110.0, 0.2, it) + tone(1_000.0, 0.2, it) },
        Signal("no bass", { it * 3 }) { tone(1_000.0, 0.4, it) },
        Signal("bass only", { it * 3 }) { tone(45.0, 0.5, it) },
        Signal("silence", { it * 3 }) { 0.0 },
        Signal("under the gate", { it * 3 }) { tone(100.0, 1e-5, it) },
        Signal("one block", { it * 2 / 5 }) { tone(100.0, 0.4, it) },
        Signal("shorter than a block", { it / 100 }) { tone(100.0, 0.4, it) },
        Signal("one frame", { 1 }) { 0.5 },
        Signal("no frames", { 0 }) { 0.0 },
    )

    /**
     * TA1: runs the real accumulator with the low-band series over nine signals (programme, without bass, bass only,
     *   silent, under the gate, one block, shorter than a block, one frame, none) at 4, 6, 6.001, 8, 44.1, 96 and
     *   192 kHz, mono and stereo, maps each result through `measurementRowFor` and asserts the row does not lack its
     *   low-band scalars, its always-present peaks are finite, the upper-band peak is absent only at 6 kHz and below,
     *   and preserving from a fully scanned row of the same audio changes nothing.
     * TA2: re-measuring a song always replaces its bass figures with the new ones.
     * TA3: local contract: a scan's row never counts as lacking the scalars. A result with no gated loudness is not
     *   written by either worker; its low band is held to the same rule.
     */
    @Test
    fun `no scan result counts as lacking its low-band scalars`() {
        var gated = 0
        var ungated = 0
        for (rate in intArrayOf(4_000, 6_000, 6_001, 8_000, 44_100, 96_000, 192_000)) {
            for (signal in signals) {
                // One channel above 44.1 kHz, to keep the run short.
                val channels = if (rate > 44_100) 1 else 2
                val frames = signal.frames(rate)
                val samples = FloatArray(frames * channels) { signal.sample((it / channels).toDouble() / rate).toFloat() }
                val accumulator = LoudnessAccumulator(channelCount = channels, sampleRateHz = rate, measureLowBand = true)
                if (frames > 0) accumulator.accumulate(samples, frames)
                val result = accumulator.finish()
                val case = "${signal.name} at $rate Hz x$channels"
                if (frames == 0) {
                    // Nothing decoded: no low band and no loudness, so neither worker writes a row.
                    assertNull(case, result.lowBand)
                    assertNull(case, result.integratedLoudnessLufs)
                    continue
                }
                val low = result.lowBand!!
                if (result.integratedLoudnessLufs != null) gated++ else ungated++

                val row = measurementRowFor(
                    song, result.integratedLoudnessLufs ?: -14.0, result.truePeakDbtp ?: -1.0,
                    LoudnessProvenance.SCANNED, low,
                )
                assertFalse("$case: $low", row.lacksLowBandScalars())
                assertTrue("$case: peaks ${low.lowPeakDbtp} ${low.shapingPeakDbtp}",
                    low.lowPeakDbtp.isFinite() && low.shapingPeakDbtp.isFinite())
                if (rate <= 6_000) assertNull(case, row.upperPeakDbtp) else assertTrue(case, row.upperPeakDbtp!!.isFinite())

                val older = row.copy(lowPeakDbtp = -3.0, shapingPeakDbtp = -3.0, lowCornerHz = null, upperPeakDbtp = -3.0)
                assertEquals(case, row, row.withLowBandScalarsPreservedFrom(older))
            }
        }
        assertTrue("both outcomes are exercised: gated=$gated ungated=$ungated", gated > 0 && ungated > 0)
    }
}
