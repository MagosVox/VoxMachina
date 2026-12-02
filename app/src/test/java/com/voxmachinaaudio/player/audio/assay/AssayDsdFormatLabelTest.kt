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

package com.voxmachinaaudio.player.audio.assay

import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Charta Unbound — Gate 1 (DSD entry requirement).
 *
 * Pure-function coverage for [AssayDsdFormatLabel.format] — the withheld
 * PCM-idiom form for DSD sources (campaign RULED decision 3). Does not
 * exercise [AssayDsdFormatLabel.derive] (requires Android [android.content.Context]
 * / [android.net.Uri] — out of scope for a pure-JVM unit test; covered by the
 * Gate-1 Veritas seam audit + on-device smoke instead).
 */
class AssayDsdFormatLabelTest {

    private fun streamInfo(rate: DsdRate?, sampleRateHz: Long) = DsdStreamInfo(
        sampleRateHz = sampleRateHz,
        channelCount = 2,
        sampleCountPerChannel = 0L,
        dsdRate = rate,
        durationMs = 0L,
        blockSizePerChannel = 4096,
        dataOffset = 0L,
        dataSize = 0L,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
    )

    @Test
    fun `DSD64 label carries rate name and MHz figure`() {
        val label = AssayDsdFormatLabel.format(streamInfo(DsdRate.DSD64, DsdRate.DSD64.bitRateHz))
        assertEquals("DSD64 / 2.8224 MHz / 1-bit", label)
    }

    @Test
    fun `DSD256 label carries rate name and MHz figure`() {
        val label = AssayDsdFormatLabel.format(streamInfo(DsdRate.DSD256, DsdRate.DSD256.bitRateHz))
        assertEquals("DSD256 / 11.2896 MHz / 1-bit", label)
    }

    @Test
    fun `unrecognized rate withholds a rate name but still reports MHz and 1-bit`() {
        val label = AssayDsdFormatLabel.format(streamInfo(null, 3_000_000L))
        assertTrue(label.contains("1-bit"))
        assertTrue(label.contains("3.0000 MHz"))
        assertTrue(label.contains("unrecognized"))
    }
}
