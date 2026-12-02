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
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, Gate 1 (H2): the depth pre-filter survives in its Wide role. Replaces
 * `GaugeDepthFilterTest`, whose pin x policy x sourceIsPcm gate rows are retired with the Vernier Gauge (I-4, CI-5);
 * the rows kept are the ones the Wide depth still depends on. Pure JVM.
 */
class WideDepthFilterTest {

    private fun candidate(alt: Int, bits: Int): TransportRegimeCandidate {
        val subslot = when (bits) { 16 -> 2; 24 -> 3; 32 -> 4; else -> bits / 8 }
        val profile = DescriptorProfile(
            interfaceNumber = 1, alternateSetting = alt, endpointAddress = 0x81, feedbackEndpointAddress = 0,
            syncType = SyncType.ASYNCHRONOUS, channelCount = 2, subslotSize = subslot, bitResolution = bits,
            maxPacketSize = 512, sampleRates = setOf(44_100, 96_000),
        )
        val fmt = when (bits) { 16 -> PayloadFormat.S16_LE; 24 -> PayloadFormat.S24_3LE; else -> PayloadFormat.S32_LE }
        return TransportRegimeCandidate(profile = profile, payloadFormat = fmt)
    }

    private val c16 = candidate(1, 16)
    private val c24 = candidate(2, 24)
    private val c32 = candidate(3, 32)
    private val all = listOf(c16, c24, c32)

    /**
     * TA1 (what tested): [filterCandidatesByWideDepth] with a null depth (Wide Auto depth, or any other policy whose
     *   caller passes null) returns the very same list instance (no filtering, no reordering); with 16, 24 and 32 it
     *   retains exactly the alternates of that depth; with a depth no alternate carries it returns an empty list.
     * TA2 (user-observable): a Wide listener who chose a bit depth gets an alternate of that depth or a refusal naming
     *   their choice (the classifier turns the empty list into WIDE_OUTPUT_TARGET_CONFLICT); a listener who left depth
     *   on Auto is never narrowed.
     * TA3 (semantics): H2 (the depth filter survives in its Wide role), Wide Measure I3 (joint rate/depth constraint,
     *   charter.VI.1 honest refusal). The retired rows (Gauge pin gating by policy and source encoding) go with
     *   CI-5.
     */
    @Test
    fun `the wide depth filter narrows by depth and is inert on null`() {
        assertSame(all, filterCandidatesByWideDepth(all, null))
        assertEquals(listOf(c16), filterCandidatesByWideDepth(all, 16))
        assertEquals(listOf(c24), filterCandidatesByWideDepth(all, 24))
        assertEquals(listOf(c32), filterCandidatesByWideDepth(all, 32))
        assertTrue(filterCandidatesByWideDepth(all, 20).isEmpty())
        assertTrue(filterCandidatesByWideDepth(emptyList(), 16).isEmpty())
    }
}
