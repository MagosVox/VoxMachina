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

// MIRROR: transcribed from audio/dither/DitherSource.kt per charter.H1.
// complete-segregation discipline. Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical.dither

/**
 * Injectable source of TPDF dither values for the heretical-side packing pipeline.
 *
 * Heretical mirror of `audio/dither/DitherSource.kt`.
 * Three declarations are bundled in this file, matching the engine-side bundling.
 *
 * Production: [HereticalRandomDitherSource] (true random, triangular PDF, unsynchronized LCG).
 * Tests: [HereticalFixedDitherSource] (deterministic, exact assertions).
 *
 * Honest Quantization (§PK1).
 * Zero [engine.*] / [audio.*] imports (charter.H1).
 */
internal interface HereticalDitherSource {
    /** Return one TPDF sample: triangular distribution in [-1.0, +1.0] range. */
    fun nextTpdf(): Float
}

/**
 * Production heretical dither — two uniform randoms subtracted for triangular PDF.
 * Range: [-1.0, +1.0]. Mean: 0.0. Variance: 1/6.
 *
 * Uses an unsynchronized LCG to avoid lock/CAS contention on the pacing thread.
 * At 48 kHz stereo with TPDF that's 192k RNG calls/sec — CAS overhead is measurable
 * on single/dual-core devices. The dither source is only called from the pacing thread,
 * so thread safety is unnecessary.
 *
 * **LCG constants transcribed verbatim from `audio/dither/DitherSource.kt`** (same constants
 * as `java.util.Random`, per Knuth TAOCP Vol 2, §3.2.1). Do NOT substitute `kotlin.random.Random`
 * here — the point is an unsynchronized LCG with zero per-call allocation.
 */
internal class HereticalRandomDitherSource : HereticalDitherSource {
    private var seed = System.nanoTime() xor 0x5DEECE66DL

    private fun nextFloat(): Float {
        // LCG — transcribed verbatim from engine-side RandomDitherSource.
        seed = (seed * 0x5DEECE66DL + 0xBL) and 0xFFFFFFFFFFFFL  // 48-bit modulus
        return ((seed ushr 24) and 0xFFFFFF).toFloat() / (1 shl 24).toFloat()
    }

    override fun nextTpdf(): Float = nextFloat() - nextFloat()
}

/**
 * Test dither — returns a fixed value every call.
 * For deterministic packer test assertions. Mirrors engine-side `FixedDitherSource`.
 */
internal class HereticalFixedDitherSource(private val value: Float = 0f) : HereticalDitherSource {
    override fun nextTpdf(): Float = value
}
