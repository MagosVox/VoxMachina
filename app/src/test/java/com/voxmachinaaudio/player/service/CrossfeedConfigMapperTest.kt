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

package com.voxmachinaaudio.player.service

import com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration
import com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset
import com.voxmachinaaudio.player.engine.dsp.CrossfeedVoicing
import com.voxmachinaaudio.player.engine.dsp.crossfeedLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedConfiguration as HereticalConfiguration
import com.voxmachinaaudio.player.heretical.dsp.crossfeedLabel as hereticalCrossfeedLabel

/**
 * The engine-to-heretical crossfeed configuration mapper (a file-level function of PlaybackService.kt),
 * reached by reflection so the test needs no widened visibility.
 */
class CrossfeedConfigMapperTest {

    private fun map(src: CrossfeedConfiguration?): HereticalConfiguration? {
        val m = Class.forName("com.voxmachinaaudio.player.service.PlaybackServiceKt")
            .getDeclaredMethod("mapEngineCrossfeedConfig", CrossfeedConfiguration::class.java)
        m.isAccessible = true
        return m.invoke(null, src) as HereticalConfiguration?
    }

    /**
     * TA1 (what tested): Maps an engine configuration for each of LOW, MEDIUM, HIGH and CUSTOM, both enabled
     *   and disabled, each carrying a custom voicing (1250 Hz, 7.5 dB, then the corners), and asserts the
     *   heretical result has the same enabled flag, the preset of the same name, the same custom numbers, and
     *   the same card label as the engine's; asserts null maps to null.
     *
     * TA2 (user-observable): A listener on the heretical (non-USB) lane gets the crossfeed they chose on the
     *   DSP screen: the same preset, and under Custom the same cut and separation, with the card naming it
     *   the way the screen does.
     *
     * TA3 (semantics): Preserves the two lanes agreeing on the preset and custom voicing a session runs (the
     *   mapper carries the custom voicing and has an arm for CUSTOM), so the same sound results in either lane.
     */
    @Test
    fun `the mapper carries enabled, preset and custom voicing for every preset including CUSTOM`() {
        val voicings = listOf(1250 to 75, 300 to 10, 300 to 150, 2000 to 10, 2000 to 150)
        for (preset in CrossfeedPreset.entries) for (enabled in listOf(true, false)) for ((cut, tenths) in voicings) {
            val custom = CrossfeedVoicing.of(cut, tenths)
            val src = CrossfeedConfiguration(enabled = enabled, preset = preset, custom = custom)
            val out = map(src)!!
            assertEquals("$preset enabled", enabled, out.enabled)
            assertEquals("$preset name", preset.name, out.preset.name)
            assertEquals("$preset custom cut", cut, out.custom.cutHz)
            assertEquals("$preset custom level", tenths, out.custom.levelTenthsDb)
            assertEquals(
                "$preset card label agrees across lanes",
                crossfeedLabel(preset, custom), hereticalCrossfeedLabel(out.preset, out.custom),
            )
        }
        assertNull(map(null))
    }
}
