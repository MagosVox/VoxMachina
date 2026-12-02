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

package com.voxmachinaaudio.player.audio.dsd

import com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-A - behaviour of [DsdModulatorSupport], the pure-Kotlin mirror of
 * the native admission predicate. Expected statuses here are hand-figured or derived by an oracle
 * of a DIFFERENT formulation (rational arithmetic over explicit rate lists) than the mirror's loops.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class DsdModulatorSupportTest {

    private val family44 = listOf(11_025, 22_050, 44_100, 88_200, 176_400, 352_800, 705_600)
    private val family48 = listOf(12_000, 24_000, 48_000, 96_000, 192_000, 384_000, 768_000)
    private val targets = listOf(2_822_400, 5_644_800, 11_289_600, 22_579_200, 45_158_400)

    /**
     * TA1 (what tested): Sweeps every integer from 1 to 800 000 through [DsdModulatorSupport.sourceFamily]
     *   and asserts it is non-null for exactly the fourteen listed family rates (seven per family,
     *   44.1 kHz and 48 kHz times 2^-2..2^4), with the right family, and null for all others
     *   (including 0, negatives, 32 000, 64 000, 22 000).
     * TA2 (user-observable): Only the sample rates the modulator can render are offered the modulated
     *   family; a 32 kHz or odd-rate file gets the typed refusal, never a garbled stream.
     * TA3 (semantics): The source families of the unit (44 100 x 2^i, 48 000 x 2^i, i in -2..4).
     */
    @Test
    fun `source families are exactly the fourteen listed rates`() {
        val expected = family44.associateWith { DsdModulatorSupport.Family.HZ_44100 } +
            family48.associateWith { DsdModulatorSupport.Family.HZ_48000 }
        for (hz in 1..800_000) assertEquals("rate $hz", expected[hz], DsdModulatorSupport.sourceFamily(hz))
        assertNull(DsdModulatorSupport.sourceFamily(0))
        assertNull(DsdModulatorSupport.sourceFamily(-44_100))
        assertNull(DsdModulatorSupport.sourceFamily(Int.MIN_VALUE))
    }

    /**
     * TA1 (what tested): Over the full grid family rate x target x channels 1..2, compares
     *   [DsdModulatorSupport.supports] with an oracle: OK iff the exact target/effective-source ratio
     *   is a power of two 2^0..2^12 (effective source = source, or source x 147/80 for the 48 kHz
     *   family) AND target >= 8 x source; otherwise UNSUPPORTED_SOURCE_RATE (plan unreachable) or
     *   OSR_BELOW_MINIMUM (reachable but under the floor). The target list is the five modulator targets,
     *   DSD64 through DSD1024. Also asserts hand-figured triples, three of them at DSD1024.
     * TA2 (user-observable): The classifier's refusal (and its named reason) matches what the unit
     *   would do for every rate/target the listener can pick.
     * TA3 (semantics): The mirror's classification rules 3-5; the native `Supports`.
     */
    @Test
    fun `the full admission grid equals an independent rational oracle`() {
        for (src in family44 + family48) for (target in targets) for (channels in 1..2) {
            val is48 = src in family48
            val effNum = if (is48) src.toLong() * 147 else src.toLong() * 80
            val effDen = 80L
            // ratio = target / (effNum / effDen) = target * effDen / effNum; power of two 2^0..2^12?
            val num = target.toLong() * effDen
            val reaches = num % effNum == 0L && (num / effNum).let { r -> r > 0 && (r and (r - 1)) == 0L && Integer.numberOfTrailingZeros(r.toInt()) in 0..12 }
            val expected = when {
                !reaches -> Status.UNSUPPORTED_SOURCE_RATE
                target.toLong() < 8L * src -> Status.OSR_BELOW_MINIMUM
                else -> Status.OK
            }
            assertEquals("src=$src target=$target ch=$channels", expected, DsdModulatorSupport.supports(src, target, channels))
        }
        // Hand-figured anchors.
        assertEquals(Status.OK, DsdModulatorSupport.supports(44_100, 2_822_400, 2)) // x64
        assertEquals(Status.OK, DsdModulatorSupport.supports(48_000, 2_822_400, 2)) // 147/80 then x32
        assertEquals(Status.OK, DsdModulatorSupport.supports(11_025, 2_822_400, 1)) // x256
        assertEquals(Status.OK, DsdModulatorSupport.supports(12_000, 2_822_400, 1)) // 22 050 then x128
        assertEquals(Status.OK, DsdModulatorSupport.supports(768_000, 22_579_200, 2)) // 1 411 200 then x16
        assertEquals(Status.OSR_BELOW_MINIMUM, DsdModulatorSupport.supports(705_600, 2_822_400, 2)) // x4 < 8
        assertEquals(Status.OK, DsdModulatorSupport.supports(352_800, 2_822_400, 2)) // x8 is exactly the floor: admitted
        assertEquals(Status.UNSUPPORTED_SOURCE_RATE, DsdModulatorSupport.supports(32_000, 2_822_400, 2))
        assertEquals(Status.UNSUPPORTED_SOURCE_RATE, DsdModulatorSupport.supports(-1, 2_822_400, 2))
        assertEquals(Status.OK, DsdModulatorSupport.supports(44_100, 45_158_400, 2)) // DSD1024: x1024
        assertEquals(Status.OK, DsdModulatorSupport.supports(705_600, 45_158_400, 2)) // x64, deepest 44.1 k family source
        assertEquals(Status.OK, DsdModulatorSupport.supports(11_025, 45_158_400, 1)) // x4096: twelve halfband stages
        assertEquals(Status.UNSUPPORTED_TARGET_RATE, DsdModulatorSupport.supports(44_100, 90_316_800, 2)) // DSD2048: not offered
    }

    /**
     * TA1 (what tested): Checks the typed-[DsdRate] overload: every [DsdModulatorSupport.TARGET_RATES]
     *   entry (DSD64 through DSD1024) agrees with the Int overload for a 44.1 kHz stereo source and is
     *   OK there; DSD2048 is UNSUPPORTED_TARGET_RATE; a zero or negative bit rate is UNSUPPORTED_TARGET_RATE.
     * TA2 (user-observable): A DSD2048 setting is refused by name as a target the modulator does not
     *   serve, not mis-modulated at a neighbouring rate; DSD1024 is served.
     * TA3 (semantics): The mirror's target rule (classification step 2) and [DsdRate].
     */
    @Test
    fun `typed targets agree with the integer overload and DSD1024 is a target and DSD2048 is not`() {
        for (rate in DsdModulatorSupport.TARGET_RATES) {
            assertEquals(
                DsdModulatorSupport.supports(44_100, rate.bitRateHz.toInt(), 2),
                DsdModulatorSupport.supports(44_100, rate, 2),
            )
        }
        assertEquals(Status.OK, DsdModulatorSupport.supports(44_100, DsdRate.DSD1024, 2))
        assertEquals(Status.UNSUPPORTED_TARGET_RATE, DsdModulatorSupport.supports(44_100, DsdRate.DSD2048, 2))
        assertEquals(Status.UNSUPPORTED_TARGET_RATE, DsdModulatorSupport.supports(44_100, 0, 2))
        assertEquals(Status.UNSUPPORTED_TARGET_RATE, DsdModulatorSupport.supports(44_100, -2_822_400, 2))
        assertEquals(Status.UNSUPPORTED_CHANNEL_COUNT, DsdModulatorSupport.supports(44_100, 2_822_400, 0))
        assertEquals(Status.UNSUPPORTED_CHANNEL_COUNT, DsdModulatorSupport.supports(44_100, 2_822_400, 3))
    }
}
