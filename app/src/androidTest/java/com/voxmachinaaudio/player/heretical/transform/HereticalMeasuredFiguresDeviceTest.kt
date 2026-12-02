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

package com.voxmachinaaudio.player.heretical.transform

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Even Interval G1-B: the heretical lane's measured figures against the REAL native `describe`. The JVM host has no native layer
 * (the figures are null there), so the snapshot's follow-the-mode rule is witnessed on silicon.
 *
 * Every test carries TA1 / TA2 / TA3 per Doctrine/test_attestation_charter.md.
 */
@RunWith(AndroidJUnit4::class)
class HereticalMeasuredFiguresDeviceTest {

    @Before
    fun requireNative() {
        assumeTrue("native transport library unavailable on this ABI", FlacNativeBridge.isAvailable())
    }

    private fun snap(mode: ResamplerFilterMode?, src: Int = 44_100, tgt: Int = 48_000) = HereticalDiagnosticsSnapshot(
        codec = null,
        sampleRateHz = tgt,
        bitsPerSample = 24,
        isCodecWitnessed = false,
        deviceProductName = "Test",
        profile = null,
        sourceSampleRateHz = src,
        resamplerFilterMode = mode,
    )

    // TA1: on the real native, 44.1 -> 48 kHz: a snapshot under MINIMUM_PHASE carries measured figures whose readout starts "measured: " and holds a ripple, a "-3 dB at" and a "phase deviation"; the same
    //   snapshot COPIED to APODIZING (the publish on a filter-mode hot swap) carries a DIFFERENT readout (the declared
    //   figures differ by mode); copied to MATHEMATICAL or to no mode the figures are null (the linear-phase pair states its design, it declares nothing); and a pair outside S (40000 -> 80000)
    //   reads "unmeasured for this pair"; src == tgt is null.
    // TA2: a listener who switches Minimum Phase to Apodizing on the heretical lane must see the card's Measured row change with the filter that plays; a row frozen at the first mode would state
    //   the passband of a filter that is no longer running.
    // TA3: HereticalDiagnosticsSnapshot.measuredFigures (lazy per instance; copy is a new instance); hereticalMeasuredFigures; describe v3 slots [15..17].
    @Test
    fun measuredFiguresFollowTheFilterModeAcrossACopy() {
        val minPhase = snap(ResamplerFilterMode.MINIMUM_PHASE)
        val a = minPhase.measuredFigures
        assertNotNull(a)
        assertTrue(a!!.readout, a.readout.startsWith("measured: ") && a.readout.contains("ripple") && a.readout.contains("-3 dB at".replace("-", "−")) && a.readout.contains("phase deviation"))
        val b = minPhase.copy(resamplerFilterMode = ResamplerFilterMode.APODIZING).measuredFigures
        assertNotNull(b)
        assertNotEquals("the readout must follow the mode: ${a.readout} vs ${b!!.readout}", a.readout, b.readout)
        assertNull(minPhase.copy(resamplerFilterMode = ResamplerFilterMode.MATHEMATICAL).measuredFigures)
        assertNull(minPhase.copy(resamplerFilterMode = null).measuredFigures)
        assertEquals("unmeasured for this pair", snap(ResamplerFilterMode.MINIMUM_PHASE, 40_000, 80_000).measuredFigures?.readout)
        assertNull(snap(ResamplerFilterMode.MINIMUM_PHASE, 48_000, 48_000).measuredFigures)
    }
}
