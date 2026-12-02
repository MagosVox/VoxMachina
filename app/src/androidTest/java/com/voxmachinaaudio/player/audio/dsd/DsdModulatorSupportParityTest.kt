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

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Shaped Bit, Gate 2-A - leg (b) of the three that pin [DsdModulatorSupport] (the Kotlin
 * mirror of the native admission predicate) to the native unit: an ON-DEVICE sweep of the whole
 * source x target x channels grid comparing the real [DsdModulatorBridge.supports] (JNI, the native
 * `DsdModulator::Supports`) with the mirror.
 *
 * Needs `libvoxmachina_secundus_transport.so`, so it lives in `androidTest/` (the JVM cannot load
 * Android native libraries). Leg (a), `DsdModulatorSupportCensusTest`, pins the mirror's constants
 * against the native source text on the host.
 *
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@RunWith(AndroidJUnit4::class)
class DsdModulatorSupportParityTest {

    /**
     * TA1 (what tested): For every source rate in {every integer 1..800 000 that is a family rate,
     *   plus a probe set of non-family rates (0, -1, 22 000, 32 000, 64 000, 88 000, 1 000 000,
     *   Int.MAX_VALUE)} x every target in {the five DSD bit rates DSD64 to DSD1024, 0, -1, 1 000 000, 90 316 800 (DSD2048, not offered)} x
     *   channels {0, 1, 2, 3}, asserts [DsdModulatorBridge.supports] (native) equals
     *   [DsdModulatorSupport.supports] (mirror), status for status.
     * TA2 (user-observable): The classifier's admission (which decides the track-skip reason the
     *   listener reads) is the verdict the native unit gives for the same triple on the device.
     * TA3 (semantics): The mirror's KDoc ("pinned against the native source by three legs");
     *   `charter.I` (no "probably fine" across the Kotlin/native seam).
     */
    @Test
    fun mirrorEqualsNativeAcrossTheGrid() {
        val familyRates = (1..800_000).filter { DsdModulatorSupport.sourceFamily(it) != null }
        val probeRates = listOf(0, -1, 22_000, 32_000, 64_000, 88_000, 1_000_000, Int.MAX_VALUE)
        val targets = DsdModulatorSupport.TARGET_BIT_RATES_HZ.map { it.toInt() } + listOf(0, -1, 1_000_000, 90_316_800)
        var compared = 0
        for (source in familyRates + probeRates) for (target in targets) for (channels in 0..3) {
            assertEquals(
                "source=$source target=$target channels=$channels",
                DsdModulatorBridge.supports(source, target, channels),
                DsdModulatorSupport.supports(source, target, channels),
            )
            compared++
        }
        assertEquals((familyRates.size + probeRates.size) * targets.size * 4, compared)
    }
}
