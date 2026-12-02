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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.PayloadFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Stated Room G3, P2-3 / SR-I9 (the export's room keys live): `EngineDiagnosticsPublisher.updateRenderFidelity(fidelity, convolver)` writes the fidelity and EVERY
 * room field of a PCM render in one copy, each gated on `convolver.masterEnabled`, so one export never pairs a live fidelity or cut with a stale room, and the room states nothing when off.
 * Hand figures are literals: room A 2,048 taps, 2 partitions (2,048 / 1,024), +3.0 dB at 6,000 Hz (0.125 x 48,000); room B 131,072 taps, 128 partitions (131,072 / 1,024), +9.0 dB at 12,000 Hz (0.25 x 48,000).
 */
class RoomKeysLiveExportTest {

    private fun session(): EngineDiagnosticsPublisher {
        val p = EngineDiagnosticsPublisher()
        val render = RenderTruth.PcmRender(
            outputSampleRateHz = 48_000, outputBitDepth = 24, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
            resamplerMode = null, resampleRatio = null, channelTransforms = emptyList(), headroomDb = null,
            fidelity = RenderFidelity.LOSSLESS_PROCESSING,
        )
        p.setStaticTier(null, render, null, null, null)
        return p
    }

    private fun roomA(enabled: Boolean = true) = ConvolverDynamicState(
        masterEnabled = enabled, loadedIrName = "A", loadedIrSourceSampleRateHz = 48_000, activeIrSampleRateHz = 48_000,
        activeIrTaps = 2_048, activeIrPartitions = 2, activeIrPeakGainDb = 3f, activeIrPeakGainHz = 6_000f, activeIrFileFrames = 2_048,
    )

    private fun roomB(enabled: Boolean = true) = ConvolverDynamicState(
        masterEnabled = enabled, loadedIrName = "B", loadedIrSourceSampleRateHz = 44_100, activeIrSampleRateHz = 48_000,
        activeIrTaps = 131_072, activeIrPartitions = 128, activeIrPeakGainDb = 9f, activeIrPeakGainHz = 12_000f, activeIrFileFrames = 150_000,
    )

    private fun pcm(p: EngineDiagnosticsPublisher) = p.diagnostics.value.render as RenderTruth.PcmRender

    // TA1: On enable, the session-start render (no room) takes room A in the same copy as the fidelity: convolverActive true, name "A", taps 2,048, partitions 2, dB 3, Hz 6,000, file frames 2,048, source rate 48,000, and the fidelity published with it.
    //   On a FLIP to B every field becomes B's at once: taps 131,072, partitions 128, dB 9, Hz 12,000, frames 150,000, source rate 44,100, name "B" (no field is A's).
    // TA2: the dossier of a listener who loaded a room mid-session states that room.
    // TA3: SR-I9 (on, flipped within one republish); production item 4 (all fields live together, never the cut keys alone).
    @Test
    fun `enable and flip republish every room field together`() {
        val p = session()
        assertFalse(pcm(p).convolverActive)
        p.updateRenderFidelity(RenderFidelity.BIT_PERFECT, roomA())
        var r = pcm(p)
        assertEquals(RenderFidelity.BIT_PERFECT, r.fidelity)
        assertTrue(r.convolverActive)
        assertEquals(Triple("A", 2_048, 2), Triple(r.convolverIrName, r.convolverIrTaps, r.convolverPartitions))
        assertEquals(3f, r.convolverPeakGainDb)
        assertEquals(6_000f, r.convolverPeakGainHz)
        assertEquals(2_048, r.convolverIrFileFrames)
        assertEquals(48_000, r.convolverIrSourceRateHz)

        p.updateRenderFidelity(RenderFidelity.LOSSLESS_PROCESSING, roomB())
        r = pcm(p)
        assertEquals(Triple("B", 131_072, 128), Triple(r.convolverIrName, r.convolverIrTaps, r.convolverPartitions))
        assertEquals(9f, r.convolverPeakGainDb)
        assertEquals(12_000f, r.convolverPeakGainHz)
        assertEquals(150_000, r.convolverIrFileFrames)
        assertEquals(44_100, r.convolverIrSourceRateHz)
        assertTrue(r.convolverActive)
    }

    // TA1: On DISABLE the dynamic state still carries the merely-loaded IR (name "B", taps 131,072, ...) with masterEnabled false; the render states NOTHING: convolverActive false and name, taps, partitions, dB, Hz, file frames and source rate all null.
    //   Re-enable restores room B whole. Then (cure C5, the convolver argument is required and a null one means NO ROOM) a republish with convolver = null writes every room field null and convolverActive false exactly as off does, while the
    //   fidelity argument is still published (LOSSLESS_PROCESSING -> BIT_PERFECT); a later non-null convolver restores room A whole.
    // TA2: an export taken with the room off, or with no room at all, does not describe a room that is not playing.
    // TA3: SR-I9 (off within one republish); production item 4 ("Every field is gated on masterEnabled inside the setter"); cure C5. Mutation: the old "null leaves the room fields as they were" branch -> after the null republish name "B" / 131,072 taps remain -> the null pins fail.
    @Test
    fun `a room that is off, or absent, states no keys`() {
        val p = session()
        p.updateRenderFidelity(RenderFidelity.LOSSLESS_PROCESSING, roomB())

        p.updateRenderFidelity(RenderFidelity.LOSSLESS_PROCESSING, roomB(enabled = false))
        val off = pcm(p)
        assertFalse(off.convolverActive)
        assertNull(off.convolverIrName); assertNull(off.convolverIrTaps); assertNull(off.convolverPartitions)
        assertNull(off.convolverPeakGainDb); assertNull(off.convolverPeakGainHz)
        assertNull(off.convolverIrFileFrames); assertNull(off.convolverIrSourceRateHz)

        p.updateRenderFidelity(RenderFidelity.LOSSLESS_PROCESSING, roomB())
        assertEquals(131_072, pcm(p).convolverIrTaps)
        assertTrue(pcm(p).convolverActive)

        // A null convolver is no room: every room field null, convolverActive false, the fidelity still written.
        p.updateRenderFidelity(RenderFidelity.BIT_PERFECT, null)
        val none = pcm(p)
        assertEquals(RenderFidelity.BIT_PERFECT, none.fidelity)
        assertFalse(none.convolverActive)
        assertNull(none.convolverIrName); assertNull(none.convolverIrTaps); assertNull(none.convolverPartitions)
        assertNull(none.convolverPeakGainDb); assertNull(none.convolverPeakGainHz)
        assertNull(none.convolverIrFileFrames); assertNull(none.convolverIrSourceRateHz)

        p.updateRenderFidelity(RenderFidelity.LOSSLESS_PROCESSING, roomA())
        assertEquals(Triple("A", 2_048, 2), Triple(pcm(p).convolverIrName, pcm(p).convolverIrTaps, pcm(p).convolverPartitions))
        assertTrue(pcm(p).convolverActive)
    }

    // TA1: A DSD render takes only the fidelity (no room fields exist on it), whatever convolver is passed; with no render published nothing is created.
    // TA3: the setter's other variants unchanged (production item 4 widens the PCM branch only).
    @Test
    fun `a DSD render and an empty publisher are untouched by the room`() {
        val p = EngineDiagnosticsPublisher()
        p.updateRenderFidelity(RenderFidelity.BIT_PERFECT, roomA())
        assertNull(p.diagnostics.value.render)
        val dsd = RenderTruth.DsdRender(
            dsdRateHz = 2_822_400L, transportMode = DsdTransportMode.NATIVE, channelCount = 2,
            outputSampleRateHz = 352_800, fidelity = RenderFidelity.LOSSLESS_PROCESSING,
            pipelineDomain = com.voxmachinaaudio.player.audio.source.PipelineDomain.DSD_NATIVE,
        )
        p.setStaticTier(null, dsd, null, null, null)
        p.updateRenderFidelity(RenderFidelity.BIT_PERFECT, roomA())
        assertEquals(dsd.copy(fidelity = RenderFidelity.BIT_PERFECT), p.diagnostics.value.render)
    }
}
