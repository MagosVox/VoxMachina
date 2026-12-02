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

package com.voxmachinaaudio.player.audio.hvc

import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Law XIV path-level proof for [NormalizationSourceResyncDecider.shouldDispatchNormalizationSourceResync]
 * (Rite of the Unbidden Level — Gate 5, Veritas [P0, Scrutator-upgraded]
 * fixup). Mirrors [HvcRgResyncDeciderTest]'s own coverage discipline.
 */
class NormalizationSourceResyncDeciderTest {

    @Test
    fun `same source, HARDWARE sink — false (self-transition)`() {
        assertFalse(
            NormalizationSourceResyncDecider.shouldDispatchNormalizationSourceResync(
                prev = NormalizationSource.REPLAYGAIN,
                new = NormalizationSource.REPLAYGAIN,
                currentSink = RgSink.HARDWARE,
            ),
        )
    }

    @Test
    fun `REPLAYGAIN to LOUDNESS while HARDWARE is live — true (the stale-gain hazard)`() {
        assertTrue(
            NormalizationSourceResyncDecider.shouldDispatchNormalizationSourceResync(
                prev = NormalizationSource.REPLAYGAIN,
                new = NormalizationSource.LOUDNESS,
                currentSink = RgSink.HARDWARE,
            ),
        )
    }

    @Test
    fun `LOUDNESS to REPLAYGAIN while HARDWARE is live — true (symmetric)`() {
        assertTrue(
            NormalizationSourceResyncDecider.shouldDispatchNormalizationSourceResync(
                prev = NormalizationSource.LOUDNESS,
                new = NormalizationSource.REPLAYGAIN,
                currentSink = RgSink.HARDWARE,
            ),
        )
    }

    @Test
    fun `NONE to LOUDNESS while HARDWARE is live — true`() {
        assertTrue(
            NormalizationSourceResyncDecider.shouldDispatchNormalizationSourceResync(
                prev = NormalizationSource.NONE,
                new = NormalizationSource.LOUDNESS,
                currentSink = RgSink.HARDWARE,
            ),
        )
    }

    @Test
    fun `a source transition while DIGITAL is the live sink — false (no FU offset to go stale)`() {
        assertFalse(
            NormalizationSourceResyncDecider.shouldDispatchNormalizationSourceResync(
                prev = NormalizationSource.REPLAYGAIN,
                new = NormalizationSource.LOUDNESS,
                currentSink = RgSink.DIGITAL,
            ),
        )
    }

    @Test
    fun `a source transition while DISABLED is the live sink — false`() {
        assertFalse(
            NormalizationSourceResyncDecider.shouldDispatchNormalizationSourceResync(
                prev = NormalizationSource.REPLAYGAIN,
                new = NormalizationSource.LOUDNESS,
                currentSink = RgSink.DISABLED,
            ),
        )
    }

    @Test
    fun `self-transition never dispatches regardless of sink`() {
        for (sink in RgSink.entries) {
            for (source in NormalizationSource.entries) {
                assertFalse(
                    "source=$source sink=$sink must not dispatch on a self-transition",
                    NormalizationSourceResyncDecider.shouldDispatchNormalizationSourceResync(
                        prev = source,
                        new = source,
                        currentSink = sink,
                    ),
                )
            }
        }
    }

    @Test
    fun `every genuine transition dispatches when HARDWARE is live — full pairwise sweep`() {
        for (prev in NormalizationSource.entries) {
            for (new in NormalizationSource.entries) {
                val expected = prev != new
                assertEquals_(
                    "prev=$prev new=$new under HARDWARE",
                    expected,
                    NormalizationSourceResyncDecider.shouldDispatchNormalizationSourceResync(prev, new, RgSink.HARDWARE),
                )
            }
        }
    }

    private fun assertEquals_(message: String, expected: Boolean, actual: Boolean) {
        org.junit.Assert.assertEquals(message, expected, actual)
    }
}
