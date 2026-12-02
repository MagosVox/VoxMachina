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

package com.voxmachinaaudio.player.ui.screens.dsp

import com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader
import com.voxmachinaaudio.player.engine.dsp.IrResampleDispatcher
import com.voxmachinaaudio.player.engine.dsp.MAX_IR_FILE_BYTES
import com.voxmachinaaudio.player.engine.dsp.formatFixed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Rite of the Stated Room G3, F-SR4 (the refusal's true sentence, SR-I10) and P2-4 (one sentence, one locale).
 *
 * The refusal is by FRAMES (262,144 per channel), so its length in time follows the file's own rate. Hand figures (frames / rate, two decimals):
 * 262,144 / 44,100 = 5.9447 -> 5.94 s; 262,145 / 44,100 = 5.9447 -> 5.94 s (both times read the same: the FRAMES are the discriminating figure);
 * 262,145 / 192,000 = 1.3653 -> 1.37 s (262,144 / 192,000 = 1.3653 too); 262,145 / 384,000 = 0.6827 -> 0.68 s.
 * The limit's time is stated at the FILE's rate: "5.94 s at that rate" at 44.1 kHz, 1.37 s at 192 kHz, 0.68 s at 384 kHz.
 * The sentences are driven through the REAL path: a WAV built here -> WavParser.parse (inside ConvolverIrLoader.load) -> the failure -> irLoadFailureMessage.
 */
class IrRefusalSentenceTest {

    private class NoResample : IrResampleDispatcher {
        override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray? = error("a refused file is never resampled")
    }

    private class NoMeasure : com.voxmachinaaudio.player.engine.dsp.IrPeakGainMeasurer {
        override fun measure(samples: FloatArray, channels: Int, rateHz: Int) = error("a refused file is never measured")
    }

    /** A mono PCM16 WAV of [frames] frames at [rate] Hz, 44-byte header, little-endian. */
    private fun wav(rate: Int, frames: Int): ByteArray {
        val data = frames * 2
        val b = java.nio.ByteBuffer.allocate(44 + data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(data)
        return b.array()
    }

    private fun message(rate: Int, frames: Int): String {
        val failure = ConvolverIrLoader(NoResample(), NoMeasure()).load(wav(rate, frames), "x", null, 48_000, 2) as ConvolverIrLoader.LoadResult.Failure
        assertEquals(ConvolverIrLoader.FailureReason.TOO_MANY_FRAMES, failure.reason)
        return irLoadFailureMessage(failure)
    }

    // TA1: 262,145 frames at 44,100 Hz reads: file 262,145 frames, 5.94 s at its 44.1 kHz rate; limit 262,144 frames, 5.94 s at that rate (the exact sentence). Both times are "5.94 s": the frame figures distinguish the file from the limit.
    //   At 192,000 Hz: 262,145 frames, 1.37 s at 192 kHz; limit 262,144, 1.37 s. At 384,000 Hz: 262,145 frames, 0.68 s at 384 kHz; limit 0.68 s. It says "impulse response", not "room".
    // TA2: the listener learns the file's length, its rate and the limit truthfully.
    // TA3: SR-I10; production item 6 (verbatim sentence from the Fabricator's report).
    @Test
    fun `the frame refusal states the file's frames and time at its own rate and the limit`() {
        assertEquals(
            "The impulse response is 262,145 frames long, 5.94 s at its 44.1 kHz rate; the convolver reads at most 262,144 frames, 5.94 s at that rate, and nothing was loaded.",
            message(44_100, 262_145),
        )
        assertEquals(
            "The impulse response is 262,145 frames long, 1.37 s at its 192 kHz rate; the convolver reads at most 262,144 frames, 1.37 s at that rate, and nothing was loaded.",
            message(192_000, 262_145),
        )
        assertEquals(
            "The impulse response is 262,145 frames long, 0.68 s at its 384 kHz rate; the convolver reads at most 262,144 frames, 0.68 s at that rate, and nothing was loaded.",
            message(384_000, 262_145),
        )
        val s = message(48_000, 300_000)
        assertTrue(s, s.contains("300,000 frames") && s.contains("6.25 s") && s.contains("48 kHz")) // 300,000 / 48,000 = 6.25 exactly
        assertFalse("never the word room", s.contains("room", ignoreCase = true))
    }

    // TA1: C1, the rate prints EXACTLY in kHz (up to three decimals, trailing zeros and point trimmed), never rounded to one decimal. Hand figures, 300,000-frame files (limit 262,144 frames):
    //   22,050 Hz: rate 22,050 / 1000 = 22.05 -> "22.05" (the old one-decimal print gave 22.1, a rate no file states). 300,000 / 22,050 = 13.60544 -> "13.61" s (22,050 x 13.6 = 299,880; 120 / 22,050 = 0.00544);
    //     262,144 / 22,050 = 11.88862 -> "11.89" s (22,050 x 11 = 242,550; 19,594 / 22,050 = 0.88862).
    //   11,025 Hz: 11.025 -> "11.025" (the old print gave 11.0 trimmed to "11"). 300,000 / 11,025 = 27.21088 -> "27.21" s (11,025 x 27 = 297,675; 2,325 / 11,025 = 0.21088);
    //     262,144 / 11,025 = 23.77723 -> "23.78" s (11,025 x 23 = 253,575; 8,569 / 11,025 = 0.77723).
    //   352,800 Hz: 352.8 -> "352.8". 300,000 / 352,800 = 0.85034 -> "0.85" s; 262,144 / 352,800 = 0.74304 -> "0.74" s (352,800 x 0.743 = 262,130.4; the remainder 13.6 / 352,800 = 0.00004).
    //   44,100 -> "44.1" and 48,000 -> "48" (the zeros and the point trimmed): 300,000 / 44,100 = 6.80272 -> "6.80" s, 262,144 / 44,100 = 5.94431 -> "5.94" s (44,100 x 5.9 = 260,190; 1,954 / 44,100 = 0.04431).
    // TA2: a listener with a 22.05 kHz or 11.025 kHz file is told the rate their file states, and times that follow from it.
    // TA3: Stated Room G3 cure C1 (Logis P1, Juris P1-1). Mutation: formatFixed(rate / 1000.0, 1).removeSuffix(".0") (the pre-cure print) -> "22.1" / "11" -> the 22.05 and 11.025 pins fail; no trailing trim -> "44.100" / "48.000" fail.
    @Test
    fun `the frame refusal prints the file's rate exactly in kilohertz`() {
        assertEquals(
            "The impulse response is 300,000 frames long, 13.61 s at its 22.05 kHz rate; the convolver reads at most 262,144 frames, 11.89 s at that rate, and nothing was loaded.",
            message(22_050, 300_000),
        )
        assertEquals(
            "The impulse response is 300,000 frames long, 27.21 s at its 11.025 kHz rate; the convolver reads at most 262,144 frames, 23.78 s at that rate, and nothing was loaded.",
            message(11_025, 300_000),
        )
        assertEquals(
            "The impulse response is 300,000 frames long, 0.85 s at its 352.8 kHz rate; the convolver reads at most 262,144 frames, 0.74 s at that rate, and nothing was loaded.",
            message(352_800, 300_000),
        )
        assertEquals(
            "The impulse response is 300,000 frames long, 6.80 s at its 44.1 kHz rate; the convolver reads at most 262,144 frames, 5.94 s at that rate, and nothing was loaded.",
            message(44_100, 300_000),
        )
        assertTrue(message(48_000, 300_000), message(48_000, 300_000).contains("at its 48 kHz rate;"))
    }

    // TA1: C2, the BYTE refusal names the binding limit and the true unit, verbatim: "The file is larger than the 16 MiB the convolver reads; an impulse response it accepts is at most 262,144 frames long, and nothing was loaded."
    //   The 16 is MAX_IR_FILE_BYTES / (1024 x 1024) = 16,777,216 / 1,048,576 = 16 and the 262,144 is ConvolverIrLoader.MAX_FILE_FRAMES grouped with the frame sentence's grouping, both READ not copied (asserted against the constants, so
    //   a constant that moves moves the sentence; a copied literal would not). It says "MiB", never "MB". The frame-refusal typed fact absent (the fallback) reads the plain longer-than sentence.
    // TA2: a listener whose file is over the byte cap learns the limit that actually binds (frames) and the unit the cap truly is.
    // TA3: Stated Room G3 cure C2 (Linguistica P2-A, Ergonomicus P2-1). Mutation: the old "16 MB, the most the convolver reads for an impulse response" text -> the verbatim pin fails; a literal 262,144 left in place after MAX_FILE_FRAMES moves -> the constant pin fails.
    @Test
    fun `the byte refusal and the fallback keep their own sentences`() {
        val byteSentence = irLoadFailureMessage(ConvolverIrLoader.LoadResult.Failure(ConvolverIrLoader.FailureReason.TOO_MANY_BYTES, "IR file exceeds 16777216 byte cap"))
        assertEquals(
            "The file is larger than the 16 MiB the convolver reads; an impulse response it accepts is at most 262,144 frames long, and nothing was loaded.",
            byteSentence,
        )
        assertEquals(16, MAX_IR_FILE_BYTES / (1024 * 1024))
        assertEquals(262_144, ConvolverIrLoader.MAX_FILE_FRAMES)
        assertTrue(byteSentence, byteSentence.contains("${MAX_IR_FILE_BYTES / (1024 * 1024)} MiB"))
        assertTrue(byteSentence, byteSentence.contains(String.format(Locale.ROOT, "%,d", ConvolverIrLoader.MAX_FILE_FRAMES) + " frames long"))
        assertFalse(byteSentence.contains(" MB"))
        assertEquals(
            "The impulse response is longer than the convolver reads, and nothing was loaded.",
            irLoadFailureMessage(ConvolverIrLoader.LoadResult.Failure(ConvolverIrLoader.FailureReason.TOO_MANY_FRAMES, "d")),
        )
    }

    // TA1: the frame sentence's digits do not follow the device locale: under GERMANY (decimal comma, dot grouping) it is byte-identical to the ROOT one. The hoisted formatFixed (Locale.ROOT) gives "2730.67" under GERMANY and
    //   "1000.50" for 1000.5 at 2 decimals,
    // TA3: P2-4; production items 5 and 6 (Locale.ROOT).
    @Test
    fun `the sentence and formatFixed are locale-proof`() {
        val saved = Locale.getDefault()
        try {
            val byteFailure = ConvolverIrLoader.LoadResult.Failure(ConvolverIrLoader.FailureReason.TOO_MANY_BYTES, "d")
            val root = message(44_100, 262_145)
            val rootBytes = irLoadFailureMessage(byteFailure)
            val rootExact = message(22_050, 300_000)
            Locale.setDefault(Locale.GERMANY)
            assertEquals(root, message(44_100, 262_145))
            assertEquals("the byte sentence's grouping is locale-proof too (C2)", rootBytes, irLoadFailureMessage(byteFailure))
            assertEquals("the exact-rate print keeps its point under a decimal comma (C1)", rootExact, message(22_050, 300_000))
            assertTrue(rootExact, rootExact.contains("22.05 kHz"))
            assertEquals("2730.67", formatFixed(2730.6667, 2))
            assertEquals("1000.50", formatFixed(1000.5, 2))
            assertEquals("12", formatFixed(12.2, 0))
        } finally {
            Locale.setDefault(saved)
        }
    }
}
