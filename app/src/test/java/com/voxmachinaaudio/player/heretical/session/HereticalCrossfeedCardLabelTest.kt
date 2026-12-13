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

package com.voxmachinaaudio.player.heretical.session

import com.voxmachinaaudio.player.heretical.dsp.CrossfeedConfiguration
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedPreset
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedVoicing
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The crossfeed card label the heretical chain builder reports, through the real [HereticalDspChainBuilder.build]
 * (the same JVM-runnable path its other tests use; the crossfeed processor is pure Kotlin).
 */
class HereticalCrossfeedCardLabelTest {

    private class EmptySource(override val sampleRateHz: Int) : PcmFloatSource {
        override val channelCount: Int = 2
        override val sourceBitDepth: Int = 24
        override val isExhausted: Boolean = true
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0
        override fun close() {}
    }

    private fun state(config: CrossfeedConfiguration?, fs: Int = 48_000) = HereticalDspChainBuilder.build(
        baseSource = EmptySource(fs), sourceSampleRateHz = fs,
        getEqConfiguration = { null },
        getConvolverConfiguration = { null },
        getLoadedConvolverIr = { null },
        getCrossfeedConfiguration = { config },
        getAuditoryCompConfiguration = { null },
    ).third

    /**
     * TA1 (what tested): Calls the real HereticalDspChainBuilder.build with crossfeed on under LOW, MEDIUM and HIGH,
     *   each beside a carried custom voicing (1700 Hz, 12.5 dB), and asserts the returned state is active and
     *   its crossfeedPreset is "Subtle", "Natural" and "Strong" (never the enum name, never the carried numbers).
     *
     * TA2 (user-observable): On a non-USB session the pipeline card's Crossfeed row reads the name of the
     *   preset the listener chose, whatever they last dialled into Custom.
     *
     * TA3 (semantics): Preserves that the builder forms the card label from the processor it built
     *   (crossfeedLabel(processor.preset, processor.voicing)) and carries it in the chain state.
     */
    @Test
    fun `a named preset reaches the card by its name`() {
        val carried = CrossfeedVoicing.of(1700, 125)
        val cases = listOf(CrossfeedPreset.LOW to "Subtle", CrossfeedPreset.MEDIUM to "Natural", CrossfeedPreset.HIGH to "Strong")
        for ((preset, name) in cases) {
            val s = state(CrossfeedConfiguration(enabled = true, preset = preset, custom = carried))
            assertTrue("$preset active", s.crossfeedActive)
            assertEquals(name, s.crossfeedPreset)
        }
    }

    /**
     * TA1 (what tested): Calls the real HereticalDspChainBuilder.build with crossfeed on under CUSTOM at
     *   1250 Hz / 7.5 dB, at 700 Hz / 6.0 dB (Natural's own numbers), at 300 Hz / 1.0 dB and at 2000 Hz /
     *   15.0 dB, at 44.1 kHz and 192 kHz, and asserts crossfeedPreset is "Custom, <cut> Hz, <level one decimal> dB"
     *   each time, never "Natural".
     *
     * TA2 (user-observable): The card names Custom and the two numbers actually running, even when they equal a preset's.
     *
     * TA3 (semantics): Preserves the label rule (never by equality of numbers) as carried by the builder's state.
     */
    @Test
    fun `Custom reaches the card as Custom and its two numbers`() {
        val cases = listOf(
            Triple(1250, 75, "Custom, 1250 Hz, 7.5 dB"),
            Triple(700, 60, "Custom, 700 Hz, 6.0 dB"),
            Triple(300, 10, "Custom, 300 Hz, 1.0 dB"),
            Triple(2000, 150, "Custom, 2000 Hz, 15.0 dB"),
        )
        for (fs in intArrayOf(44_100, 192_000)) {
            for ((cut, tenths, expected) in cases) {
                val s = state(CrossfeedConfiguration(enabled = true, preset = CrossfeedPreset.CUSTOM, custom = CrossfeedVoicing.of(cut, tenths)), fs)
                assertEquals("@$fs", expected, s.crossfeedPreset)
            }
        }
    }

    /**
     * TA1 (what tested): Calls the real HereticalDspChainBuilder.build with crossfeed off (enabled false) and with
     *   no configuration, and asserts the state is inactive with a null crossfeedPreset.
     *
     * TA2 (user-observable): With crossfeed off the card's Crossfeed row names no choice.
     *
     * TA3 (semantics): Preserves that the label exists only for a processor that was built.
     */
    @Test
    fun `no crossfeed processor means no label`() {
        for (config in listOf(null, CrossfeedConfiguration(enabled = false, preset = CrossfeedPreset.HIGH, custom = CrossfeedVoicing.of(700, 60)))) {
            val s = state(config)
            assertFalse(s.crossfeedActive)
            assertNull(s.crossfeedPreset)
        }
    }
}
