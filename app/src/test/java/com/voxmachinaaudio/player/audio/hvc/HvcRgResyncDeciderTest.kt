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

import com.voxmachinaaudio.player.engine.gain.RgSink
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Law XIV path-level proof for [HvcRgResyncDecider.shouldDispatchHvcRgResync]
 * (Rite of the Remembered Sink — G2, I-RG-SINK-TRANSITION-CORRECTS-WITH-RATIONALE).
 *
 * Covers the full 3×3 transition matrix over [RgSink]. The predicate fires only on
 * transitions where the previous and new sinks differ AND HARDWARE is involved on
 * at least one side. Self-transitions and DIGITAL ↔ DISABLED transitions return
 * false. Pure-JVM — no Android types required.
 */
class HvcRgResyncDeciderTest {

    @Test
    fun `DISABLED to DISABLED — false (self-transition)`() {
        assertFalse(HvcRgResyncDecider.shouldDispatchHvcRgResync(RgSink.DISABLED, RgSink.DISABLED))
    }

    @Test
    fun `DISABLED to DIGITAL — false (non-HARDWARE-involved)`() {
        assertFalse(HvcRgResyncDecider.shouldDispatchHvcRgResync(RgSink.DISABLED, RgSink.DIGITAL))
    }

    @Test
    fun `DISABLED to HARDWARE — true (HARDWARE on new)`() {
        assertTrue(HvcRgResyncDecider.shouldDispatchHvcRgResync(RgSink.DISABLED, RgSink.HARDWARE))
    }

    @Test
    fun `DIGITAL to DISABLED — false (non-HARDWARE-involved)`() {
        assertFalse(HvcRgResyncDecider.shouldDispatchHvcRgResync(RgSink.DIGITAL, RgSink.DISABLED))
    }

    @Test
    fun `DIGITAL to DIGITAL — false (self-transition)`() {
        assertFalse(HvcRgResyncDecider.shouldDispatchHvcRgResync(RgSink.DIGITAL, RgSink.DIGITAL))
    }

    @Test
    fun `DIGITAL to HARDWARE — true (HARDWARE on new)`() {
        assertTrue(HvcRgResyncDecider.shouldDispatchHvcRgResync(RgSink.DIGITAL, RgSink.HARDWARE))
    }

    @Test
    fun `HARDWARE to DISABLED — true (HARDWARE on prev, FU baked offset must clear)`() {
        assertTrue(HvcRgResyncDecider.shouldDispatchHvcRgResync(RgSink.HARDWARE, RgSink.DISABLED))
    }

    @Test
    fun `HARDWARE to DIGITAL — true (HARDWARE on prev, prevents double application)`() {
        assertTrue(HvcRgResyncDecider.shouldDispatchHvcRgResync(RgSink.HARDWARE, RgSink.DIGITAL))
    }

    @Test
    fun `HARDWARE to HARDWARE — false (self-transition)`() {
        assertFalse(HvcRgResyncDecider.shouldDispatchHvcRgResync(RgSink.HARDWARE, RgSink.HARDWARE))
    }
}
