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

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.heretical.dsp.BiquadBand
import com.voxmachinaaudio.player.heretical.dsp.ConvolverIr
import com.voxmachinaaudio.player.heretical.dsp.ConvolverProcessor
import com.voxmachinaaudio.player.heretical.dsp.EqMode
import com.voxmachinaaudio.player.heretical.dsp.EqProcessor
import com.voxmachinaaudio.player.heretical.dsp.FilterType
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Anchored Ceiling cure round (the Errant's P2-1), on a device against the REAL native library: the graphic EQ's end-of-stream figure on the HERETICAL lane
 * (its getter is a JNI call, so no arm but the JVM fallback is reachable on the JVM), the ENGINE EqProcessor's production constructor beside it, and the heretical chain's
 * summed tail (EQ + room in series) through the REAL [HereticalDspChainSource] (its `liveTailFrames()` sum, its arming and countdown), drained to exhaustion.
 *
 * Hand figures (never read from nativeFirTaps): the tap tier is compute_fir_tap_count (<= 60 kHz: 4,096; <= 120 kHz: 8,192; <= 240 kHz: 16,384; <= 480 kHz: 32,768; above: 65,536),
 * the block eq_fir_block_for_rate (1,024 at the top tier, else 256): 44.1 kHz -> 256 + 4,096 - 1 = 4,351; 96 kHz -> 256 + 8,192 - 1 = 8,447; 768 kHz -> 1,024 + 65,536 - 1 = 66,559.
 * The room (64 taps, block 1,024): 1,024 + 64 - 1 = 1,087. DECLARED SEAM: the upstream is a scripted finite source; the loop's admission past the content bound is
 * proven in HereticalRoomTailAdmissionTest (JVM); here the chain's own arithmetic runs on the real native stages.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(AndroidJUnit4::class)
class EqTailFigureInstrumentedTest {

    companion object {
        @BeforeClass @JvmStatic fun load() { System.loadLibrary("voxmachina_secundus_transport") }
    }

    private val bands = listOf(BiquadBand(1000f, 6f, 1f, FilterType.PEAK, true), BiquadBand(60f, 4f, 0.7f, FilterType.PEAK, true))
    private val flat = listOf(BiquadBand(1000f, 0f, 1f, FilterType.PEAK, true))

    /** The host gtest's cell-0 table (the ten-band "consumer V", equal_depth_conv_reference.h): its kernel's last tap x gain is -246 dB re peak, measured on the host, so the last image stands above round-off. */
    private val tenBand = listOf(31.5f to 5f, 63f to 4f, 125f to 2f, 250f to 0f, 500f to -1f, 1000f to -2f, 2000f to 0f, 4000f to 2f, 8000f to 3f, 16000f to 1f)
        .map { (f, g) -> BiquadBand(f, g, 1f, FilterType.PEAK, true) }
    private val engineBands = listOf(
        com.voxmachinaaudio.player.engine.dsp.BiquadBand(1000f, 6f, 1f, com.voxmachinaaudio.player.engine.dsp.FilterType.PEAK, true),
    )

    /**
     * TA1 (what tested): the heretical EqProcessor's tailFrames on the real native EQ: GRAPHIC non-flat at 44.1 / 96 / 768 kHz = 4,351 / 8,447 / 66,559; the same unit
     *   PARAMETRIC = 0; GRAPHIC with a flat table = 0; GRAPHIC again = the figure; after destroy() = 0. The ENGINE EqProcessor (production constructor, real native) at
     *   44.1 kHz GRAPHIC = 4,351 and PARAMETRIC = 0, destroyed 0.
     * TA2 (user-observable): on both lanes, a track that ends with the graphic EQ on plays the EQ filter's ring-out whole; parametric or flat owes nothing.
     * TA3 (semantics): the cure's contract (block + the live FIR's taps - 1 when graphic-live; 0 parametric, flat, destroyed).
     */
    @Test
    fun the_graphic_eq_figure_is_block_plus_taps_minus_one_on_the_real_native_and_zero_otherwise() {
        for ((rate, figure) in listOf(44_100 to 4_351, 96_000 to 8_447, 768_000 to 66_559)) {
            val eq = EqProcessor(rate)
            eq.configure(bands, 0f, 0f, EqMode.GRAPHIC)
            assertEquals("heretical graphic @ $rate", figure, eq.tailFrames)
            eq.configure(bands, 0f, 0f, EqMode.PARAMETRIC)
            assertEquals("heretical parametric @ $rate", 0, eq.tailFrames)
            eq.configure(flat, 0f, 0f, EqMode.GRAPHIC)
            assertEquals("heretical flat @ $rate", 0, eq.tailFrames)
            eq.configure(bands, 0f, 0f, EqMode.GRAPHIC)
            assertEquals("heretical graphic again @ $rate", figure, eq.tailFrames)
            eq.destroy()
            assertEquals("heretical destroyed @ $rate", 0, eq.tailFrames)
        }
        val engine = com.voxmachinaaudio.player.engine.dsp.EqProcessor(44_100)
        engine.configure(engineBands, 0f, 0f, com.voxmachinaaudio.player.engine.dsp.EqMode.GRAPHIC)
        assertEquals("engine graphic @ 44.1 kHz", 4_351, engine.tailFrames)
        engine.configure(engineBands, 0f, 0f, com.voxmachinaaudio.player.engine.dsp.EqMode.PARAMETRIC)
        assertEquals("engine parametric", 0, engine.tailFrames)
        engine.destroy()
        assertEquals("engine destroyed", 0, engine.tailFrames)
    }

    /** [frames] of silence with a 0.25 impulse on the last frame, then the end. */
    private class Impulse(private val frames: Int) : PcmFloatSource {
        private var at = 0
        override val sampleRateHz = 44_100
        override val channelCount = 2
        override val sourceBitDepth = 32
        override val isExhausted: Boolean get() = at >= frames
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, frames - at)
            for (i in 0 until n) { val v = if (at + i == frames - 1) 0.25f else 0f; target[2 * i] = v; target[2 * i + 1] = v }
            at += n
            return n
        }
        override fun close() {}
    }

    /**
     * TA1 (what tested): the REAL HereticalDspChainSource over a 4,000-frame upstream (0.25 impulse on its last frame, index 3,999) with the REAL native graphic EQ (44.1 kHz:
     *   4,351; the host gtest's cell-0 ten-band table, whose kernel tail is measured on the host) and the REAL native room (64 taps, 1.0 at 0 and 0.5 at 63; 1,087) in series, read in 1,024-frame requests until it reports exhausted: the frames emitted equal
     *   4,000 + 4,351 + 1,087 = 9,438 (the summed tail, whole and not a frame more); once exhausted further reads return 0. MEASURED, against a round-off floor measured where the
     *   exact output is zero (100 x the largest |y| from the content's end up to the first image at 3,999 + 256 + 1,024 = 5,279): the first output above it is at 5,279 and the
     *   last at 9,437, the last frame emitted (the impulse through the EQ's last tap and the room's last tap; measured 4.05e-14, = 0.25 x 0.5 x the host's 3.24e-13). Control: the EQ PARAMETRIC: 4,000 + 1,087 = 5,087.
     *   TABLE-DEPENDENT, declared: the landing above round-off depends on the curve. A first run with a two-band curve (+6 dB at 1 kHz, +4 dB at 60 Hz) ended above its floor at 9,091
     *   (346 frames short of the figure; the last frame 5.6e-17, about -307 dB, nonzero but under the floor). That is why the host gtest's ten-band table is used here. The figure is the
     *   kernel's whole support and never short (the host gtest: nothing above round-off past it); for some curves it overstates by frames all below about -240 dB.
     * TA2 (user-observable): on the heretical lane, with the graphic EQ and a room engaged, the end of a track plays both ring-outs whole.
     * TA3 (semantics): the cure's contract (the summed chain tail is written whole at the end of a stream); the content cut-off law.
     */
    @Test
    fun the_heretical_chain_plays_the_eq_and_room_tails_whole() {
        fun run(mode: EqMode): FloatArray {
            val eq = EqProcessor(44_100).also { it.configure(tenBand, 0f, 0f, mode) }
            val ir = FloatArray(64).also { it[0] = 1f; it[63] = 0.5f }
            val room = ConvolverProcessor(44_100, 2, 1024, ConvolverIr(ir, 64, 1, 44_100, 44_100, 0f, "witness", null, ir))
            val chain = HereticalDspChainSource(Impulse(4_000), eq, room, null, null)
            val out = ArrayList<Float>()
            val buf = FloatArray(1024 * 2)
            var guard = 0
            while (!chain.isExhausted && guard++ < 1_000) {
                val n = chain.readInterleaved(buf, 1024)
                for (i in 0 until n) out.add(buf[2 * i])
            }
            assertTrue("the chain reached its end", chain.isExhausted)
            assertEquals("nothing after the end", 0, chain.readInterleaved(buf, 1024))
            room.destroy()
            eq.destroy()
            return out.toFloatArray()
        }
        val y = run(EqMode.GRAPHIC)
        assertEquals("content + EQ figure + room figure", 9_438, y.size)
        var noise = 0.0
        for (n in 4_000 until 5_279) noise = maxOf(noise, Math.abs(y[n].toDouble()))
        val floor = 100.0 * noise
        val above = y.indices.filter { it >= 4_000 && Math.abs(y[it].toDouble()) > floor }
        android.util.Log.i("EqTailFigure", "heretical chain: floor ${floor}, first above ${above.firstOrNull()}, last above ${above.lastOrNull()}, last |y| ${y.last()}")
        assertEquals("the first image: one EQ block and one room block after the last input", 5_279, above.first())
        assertEquals("the last output above round-off is the last frame emitted", 9_437, above.last())
        assertEquals("a parametric EQ adds no tail", 5_087, run(EqMode.PARAMETRIC).size)
    }
}
