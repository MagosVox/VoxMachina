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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.ui.screens.settings.widePickerAdmittedPairs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, G2 (U3): Wide's capability witnesses are kept only where the alternate's channel count IS
 * Wide's wire for that rate (`wideWireChannelCount`, called per witness rate), so the picker, the save door
 * (`wideOutputTargetIsAdmissible`) and the runtime classifier answer the same question. Drives the real witness
 * projection, the real picker pairs and the real `RegimeClassifier.classify` (runtime shape: scan baseline supplied).
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class WideWireWitnessTest {

    private val quirks = DeviceQuirkRegistry.DEFAULT

    private fun alt(alt: Int, channels: Int, depth: Int, rates: Set<Int>): DescriptorProfile =
        TestProfiles.alt2S24().copy(
            alternateSetting = alt, channelCount = channels, bitResolution = depth,
            subslotSize = if (depth == 16) 2 else 3, sampleRates = rates,
        )

    private val grid = listOf(44_100, 96_000).flatMap { r -> listOf(16, 24).map { d -> r to d } }

    /** Whether the runtime classifier plays a stereo track at exactly this pair on these profiles. */
    private fun classifierPlays(profiles: List<DescriptorProfile>, rate: Int, depth: Int): Boolean =
        RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = rate, requestedChannelCount = 2, policy = FidelityPolicy.WIDE,
            sourceFormat = SourceFormat(rate, 2, depth), codecClass = CodecClass.UNCOMPRESSED,
            wideOutputTarget = WideOutputTarget(rate, depth), scanBaselineRateHz = rate,
        ) is RegimeSelection.Selected

    private fun pairs(profiles: List<DescriptorProfile>) = widePickerAdmittedPairs(profiles, quirks).pairs.toSet()

    /**
     * TA1 (what tested): On a stereo DAC whose 96 kHz is carried only by a six-channel alternate, and on a stereo DAC whose
     *   96 kHz is carried only by a mono alternate, reads `widePcmCapabilityWitnesses`, the picker's pairs and
     *   `wideOutputTargetIsAdmissible` over a rate x depth grid; requires the multichannel / mono-alternate pair absent
     *   from all three, the stereo pair present, and the three answers equal the runtime classifier's Selected/Rejected
     *   at every grid cell.
     * TA2 (user-observable): The Wide output picker never offers a rate/depth that, once chosen, would skip every
     *   track because the DAC carries it only on a wire Wide does not use (six-channel, or mono beside a stereo path).
     * TA3 (semantics): Chosen Measure I-6 / G-5 "Per DAC" (one predicate with the classifier) and Channel Witness I1/I2
     *   (each offered pair has one actual admitted descriptor at the wire).
     */
    @Test
    fun `a pair carried only off the wire is never offered and the picker door and classifier agree`() {
        val stereo = alt(2, 2, 24, setOf(44_100))
        for ((label, off) in listOf(
            "six-channel alternate" to alt(3, 6, 24, setOf(96_000)),
            "mono alternate beside a stereo DAC" to alt(3, 1, 24, setOf(96_000)),
        )) {
            val profiles = listOf(stereo, off)
            val witnesses = widePcmCapabilityWitnesses(profiles, quirks)
            assertTrue("$label: 96k has no witness", witnesses.none { it.rateHz == 96_000 })
            assertTrue("$label: 44.1k stereo is witnessed", witnesses.any { it.rateHz == 44_100 && it.channelCount == 2 })
            assertEquals(label, setOf(44_100 to 24), pairs(profiles))
            for ((rate, depth) in grid) {
                val admissible = wideOutputTargetIsAdmissible(WideOutputTarget(rate, depth), profiles, quirks)
                assertEquals("$label door $rate/$depth", (rate to depth) in pairs(profiles), admissible)
                assertEquals("$label classifier $rate/$depth", admissible, classifierPlays(profiles, rate, depth))
            }
        }
    }

    /**
     * TA1 (what tested): On a mono-only DAC (mono 24-bit at 44.1 and 96 kHz) reads the witnesses, the picker pairs and the
     *   save door, then classifies a stereo track at each pair; requires the mono pairs offered (witness channelCount 1),
     *   the door admitting them, and the classifier Selecting each at one channel. A second mono-only DAC whose 96 kHz is
     *   carried only by a six-channel alternate (the wire is rate-keyed: mono at 44.1, none at 96) offers 44.1 kHz only.
     * TA2 (user-observable): A listener whose DAC can play only mono still gets a Wide output choice (its mono formats),
     *   and a rate the DAC carries only as six channels is not offered there either.
     * TA3 (semantics): Chosen Measure G-4 (mono wire on a DAC with no stereo alternate) and I-6 (Wide offered there);
     *   `wideWireChannelCount` is keyed per rate and the witness filter calls it per witness rate.
     */
    @Test
    fun `a mono only DAC offers its mono pairs and the wire is read per rate`() {
        val monoOnly = listOf(alt(2, 1, 24, setOf(44_100, 96_000)))
        val witnesses = widePcmCapabilityWitnesses(monoOnly, quirks)
        assertTrue(witnesses.isNotEmpty() && witnesses.all { it.channelCount == 1 })
        assertEquals(setOf(44_100 to 24, 96_000 to 24), pairs(monoOnly))
        for ((rate, depth) in grid) {
            val admissible = wideOutputTargetIsAdmissible(WideOutputTarget(rate, depth), monoOnly, quirks)
            assertEquals("door $rate/$depth", depth == 24, admissible)
            assertEquals("classifier $rate/$depth", admissible, classifierPlays(monoOnly, rate, depth))
        }

        val rateKeyed = listOf(alt(2, 1, 24, setOf(44_100)), alt(3, 6, 24, setOf(96_000)))
        assertEquals("mono at 44.1 kHz only; the six-channel 96 kHz is off the wire", setOf(44_100 to 24), pairs(rateKeyed))
        assertTrue(wideOutputTargetIsAdmissible(WideOutputTarget(44_100, 24), rateKeyed, quirks))
        assertFalse(wideOutputTargetIsAdmissible(WideOutputTarget(96_000, 24), rateKeyed, quirks))
        assertFalse(classifierPlays(rateKeyed, 96_000, 24))
    }
}
