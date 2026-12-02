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

package com.voxmachinaaudio.player.ui.screens.annex

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import com.voxmachinaaudio.player.engine.regime.widePcmCapabilityWitnesses
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, G2 (U5): the Whetstone under Wide. Drives the real [whetstoneEnabled] and
 * [wideOutputDepthBits] with witnesses from the real `widePcmCapabilityWitnesses`. The `annexActive` offer decision is no longer
 * inline in the composable: since the Rite of the Concordant Postures, G2 (C4) it is the pure function `annexActive`, tested at plain
 * JVM in `AnnexActiveOfferTest` (the three source/render states, G-7 widened, P-1(a)/(b)); this class keeps the no-render capability
 * model ([whetstoneEnabled], the one UI-side rule) and the Wide depth. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class WhetstoneWideEnabledTest {

    private fun alt(alt: Int, depth: Int, rates: Set<Int>): DescriptorProfile =
        TestProfiles.alt2S24().copy(
            alternateSetting = alt, bitResolution = depth,
            subslotSize = if (depth == 16) 2 else if (depth == 24) 3 else 4, sampleRates = rates,
        )

    private val admitted = computeAdmittedPairs(listOf(alt(1, 24, setOf(44_100))))
    private val quirk = DeviceQuirkRegistry.DEFAULT

    private fun witnesses(vararg profiles: DescriptorProfile) = widePcmCapabilityWitnesses(profiles.toList(), quirk)

    private fun enabled(depth: Int?, annexActive: Boolean = true) = whetstoneEnabled(
        annexActive = annexActive, underWide = true, wideOutputDepthBits = depth, sourceBitDepthBits = 24, admitted = admitted,
    )

    /**
     * TA1 (what tested): `whetstoneEnabled(underWide = true)` with `wideOutputDepthBits` 24 (explicit), 32 (explicit) and
     *   null (no witnessed output), and with annexActive false; then `wideOutputDepthBits` over real Wide witnesses: a DAC
     *   with 24- and 32-bit alternates at 96 kHz (Auto = 32), a pair rate only a 24-bit alternate carries (24), a 16/24
     *   DAC (24), an explicit depth overriding the witnesses, and no witnesses (null). Requires 24 on, 32 off, null off,
     *   inactive off; Auto with a 32-bit wire witness off, with max 24 on.
     * TA2 (user-observable): Under Wide the Burr (dither) chips are offered exactly when Wide's one output is below 32
     *   bits (where the packer dithers), and greyed when the output is 32-bit or unknown, so the chip never promises a
     *   dither that cannot act.
     * TA3 (semantics): Chosen Measure H5 / G-7 (Whetstone offered under Wide; widened by the Concordant Postures, whose full offer
     *   table is pinned in `AnnexActiveOfferTest`), I-BP-at-UI guard kept, PK1 (no dither at S32).
     */
    @Test
    fun `under wide the burr follows the wide output depth`() {
        assertTrue(enabled(24))
        assertFalse(enabled(32))
        assertFalse("no witnessed output", enabled(null))
        assertFalse("I-BP guard", enabled(24, annexActive = false))

        val high = witnesses(alt(1, 24, setOf(96_000)), alt(2, 32, setOf(96_000, 192_000)))
        assertEquals(32, wideOutputDepthBits(null, high, 96_000))
        assertFalse("Auto with a 32-bit wire witness", enabled(wideOutputDepthBits(null, high, 96_000)))
        assertEquals(
            "only the 24-bit alternate carries 44.1k", 24,
            wideOutputDepthBits(null, witnesses(alt(1, 24, setOf(44_100)), alt(2, 32, setOf(96_000))), 44_100),
        )
        val low = witnesses(alt(1, 16, setOf(96_000)), alt(2, 24, setOf(96_000)))
        assertTrue("Auto with max 24", enabled(wideOutputDepthBits(null, low, 96_000)))
        assertEquals("explicit depth wins", 16, wideOutputDepthBits(16, high, 96_000))
        assertNull(wideOutputDepthBits(null, emptyList(), 96_000))
    }

    /**
     * TA1 (what tested): `whetstoneEnabled(underWide = false, ...)` (Source Matching) with a 24-bit source on a 16/24 DAC
     *   and a Wide depth argument of 32 supplied (still on: ignored), and a 32-bit source on a 32-bit-only DAC (off).
     * TA2 (user-observable): A Source Matching listener sees the Burr exactly as before this campaign.
     * TA3 (semantics): CI-8 (other postures unchanged); the Source Matching branches are preserved.
     */
    @Test
    fun `source matching branches are unchanged and ignore the wide depth`() {
        smBranches()
    }

    /**
     * TA1 (what tested): `wideAnnexPairRateHz` with an explicit target rate (wins over a playing PCM rate), a playing PCM
     *   rate under a WIDE session (used), under a Source Matching session or no session (ignored: null), and nothing
     *   known (null). `wideOutputDepthBits` with an unknown pair rate: a supplied selection depth is used, else the
     *   highest witnessed; with a known rate the selection depth is ignored; an explicit depth wins.
     * TA2 (user-observable): The Burr chip's Wide verdict follows the pair the Engine will actually play: a rate heard from
     *   a Source Matching track never decides Wide's depth, and an explicit choice always does.
     * TA3 (semantics): Chosen Measure H5 / G-7; the soft corner is named, not hidden. The session policy argument is the
     *   WITNESS (`sessionPolicyOf`: the policy the playing session was BUILT under, Concordant Postures C1), not the configured
     *   one; that the Annex passes it is pinned by `SessionPolicyWitnessSourcePinTest`. The `ready=false` gating of the
     *   target happens in `MainActivity` (a composable seam): declared, not tested.
     */
    @Test
    fun `the annex pair rate is explicit then the playing rate only under a wide session`() {
        val wide = com.voxmachinaaudio.player.common.FidelityPolicy.WIDE
        val sm = com.voxmachinaaudio.player.common.FidelityPolicy.SOURCE_MATCHING
        assertEquals(48_000, wideAnnexPairRateHz(48_000, sm, 96_000))
        assertEquals(96_000, wideAnnexPairRateHz(null, wide, 96_000))
        assertNull(wideAnnexPairRateHz(null, sm, 96_000))
        assertNull(wideAnnexPairRateHz(null, null, 96_000))
        assertNull(wideAnnexPairRateHz(null, wide, null))

        val w = witnesses(alt(1, 24, setOf(96_000)), alt(2, 32, setOf(192_000)))
        assertEquals("unknown rate: the selection depth", 24, wideOutputDepthBits(null, w, null, selectionDepthBits = 24))
        assertEquals("unknown rate, no selection: highest at any rate", 32, wideOutputDepthBits(null, w, null))
        assertEquals("known rate ignores the selection", 24, wideOutputDepthBits(null, w, 96_000, selectionDepthBits = 32))
        assertEquals("explicit wins", 16, wideOutputDepthBits(16, w, null, selectionDepthBits = 24))
    }

    private fun smBranches() {
        val sm = computeAdmittedPairs(listOf(alt(1, 16, setOf(44_100)), alt(2, 24, setOf(44_100))))
        assertTrue(whetstoneEnabled(true, false, 32, 24, sm))
        assertFalse(whetstoneEnabled(true, false, null, 32, computeAdmittedPairs(listOf(alt(1, 32, setOf(44_100))))))
    }
}
