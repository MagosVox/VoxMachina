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

import com.voxmachinaaudio.player.common.SessionClipLedger
import com.voxmachinaaudio.player.heretical.dither.HereticalDitherMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of the Unfolded Descent, G2-A (Juris P2-2): the heretical twin of the engine's PcmPacker overshoot pin
 * (PcmPackerTest `a 1_09 float sample saturates and is counted in every payload format and never wraps`).
 * The sovereign decimator's float output is not clamped in the core; the sink owns saturation. Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md.
 */
class HereticalPcmPackerOvershootTest {

    private fun pack(input: FloatArray, spec: HereticalPcmSpec, ledger: SessionClipLedger? = null): Pair<Long, ByteArray> {
        val out = ByteArray(input.size / 2 * spec.bytesPerFrame())
        val packed = HereticalPcmPacker.packInto(input, input.size, spec, out, HereticalDitherMode.NONE, null, ledger)
        return packed.clippedSamples to out
    }

    // TA1: packs [1.09, -1.09] (the decimator's measured step overshoot and its mirror) through HereticalPcmPacker.packInto in S16_LE, S24_3LE, S24In32 and S32_LE (dither NONE) and asserts:
    //      clippedSamples == 2; the +1.09 and -1.09 samples' bytes equal those of +1.0 and -100.0 (the positive and negative rails: saturated, not wrapped); a control packing [1.0, -1.0] counts zero, so the
    //      count is not a constant. For S16_LE the +1.09 sample is read back as a signed short and equals +32767 (a wrap would be negative). A SessionClipLedger passed in receives exactly the packer's count.
    // TA2: a DSD track that peaks past full scale on the heretical path plays as a clean flat-topped peak and the session's clip count records it; it never wraps into a full-scale click of the opposite sign.
    // TA3: Rite of the Unfolded Descent I2/I10 overshoot ruling ("no clamp goes in the core; the sink's handling is G2's"); Charter I.1 (explicit saturation, never implicit overflow); engine twin PcmPackerTest; G-CLIP I13a.
    @Test
    fun `a 1_09 float sample saturates and is counted in every heretical payload format and never wraps`() {
        val overshoot = floatArrayOf(1.09f, -1.09f)
        val rails = floatArrayOf(1.0f, -100.0f)
        val atFullScale = floatArrayOf(1.0f, -1.0f)
        for (spec in HereticalPcmSpec.values()) {
            val (count, bytes) = pack(overshoot, spec)
            val (_, railBytes) = pack(rails, spec)
            assertEquals("$spec: both overshoot samples are counted", 2L, count)
            assertArrayEquals("$spec: +1.09 equals the positive rail, -1.09 the negative rail (no wrap)", railBytes, bytes)
            assertEquals("$spec: full scale itself is not counted", 0L, pack(atFullScale, spec).first)
            val ledger = SessionClipLedger()
            pack(overshoot, spec, ledger)
            assertEquals("$spec: the ledger holds the packer's count", 2L, ledger.snapshot().hereticalPackerClamps)
        }
        val s16 = pack(overshoot, HereticalPcmSpec.S16_LE).second
        val first = ((s16[1].toInt() shl 8) or (s16[0].toInt() and 0xFF)).toShort().toInt()
        assertEquals("S16 +1.09 saturates at +32767", 32_767, first)
    }
}
