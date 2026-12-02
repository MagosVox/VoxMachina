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

package com.voxmachinaaudio.player.audio.dither

/**
 * Injectable source of TPDF dither values.
 *
 * Production: [RandomDitherSource] (true random, triangular PDF).
 * Tests: [FixedDitherSource] (deterministic, exact assertions).
 *
 * Honest Quantization (§PK1).
 */
interface DitherSource {
    /** Return one TPDF sample: triangular distribution in [-1.0, +1.0] range. */
    fun nextTpdf(): Float
}

/**
 * Production dither — two uniform randoms subtracted for triangular PDF.
 * Range: [-1.0, +1.0]. Mean: 0.0. Variance: 1/6.
 *
 * Uses an unsynchronized LCG instead of java.util.Random to avoid
 * AtomicLong CAS contention on the pacing thread. At 48 kHz stereo
 * with TPDF, that's 192k RNG calls/sec — CAS overhead is measurable
 * on single/dual-core devices. The dither source is only called from
 * the pacing thread, so thread safety is unnecessary.
 *
 * Same LCG constants as java.util.Random (Knuth TAOCP Vol 2, §3.2.1).
 */
class RandomDitherSource : DitherSource {
    private var seed = System.nanoTime() xor 0x5DEECE66DL

    private fun nextFloat(): Float {
        seed = (seed * 0x5DEECE66DL + 0xBL) and 0xFFFFFFFFFFFFL  // 48-bit modulus
        return ((seed ushr 24) and 0xFFFFFF).toFloat() / (1 shl 24).toFloat()
    }

    override fun nextTpdf(): Float = nextFloat() - nextFloat()
}

/**
 * Test dither — returns a fixed value every call.
 * For deterministic packer test assertions.
 */
class FixedDitherSource(private val value: Float = 0f) : DitherSource {
    override fun nextTpdf(): Float = value
}
