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

package com.voxmachinaaudio.player.audio.transform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Witnessed Channel Order — Gate 1 proof.
 *
 * Pure JVM, no device: parses a synthetic CHNL-declared 4CC list through
 * [DsdiffChannelOrderResolver] and asserts the correct `{layout, permutation}` for a
 * WAVEX-declared 5.1 (identity permutation), a NON-WAVEX declared 5.1 (correct
 * non-identity permutation), a 3.0 order, and the refuse cases enumerated by
 * campaign §III.2: unknown 4CC, duplicate role, missing role / count mismatch.
 */
class DsdiffChannelOrderResolverTest {

    @Test
    fun `null declared list resolves to null -- no declared order witnessed`() {
        assertNull(DsdiffChannelOrderResolver.resolve(null))
    }

    @Test
    fun `WAVEX-order 5_1 resolves to FIVE_POINT_ONE with identity permutation`() {
        val declared = listOf("SLFT", "SRGT", "C   ", "LFE ", "LS  ", "RS  ")
        val result = DsdiffChannelOrderResolver.resolve(declared)

        assertTrue(result is DsdiffChannelOrderResolution.Resolved)
        val resolved = result as DsdiffChannelOrderResolution.Resolved
        assertEquals(ChannelLayout.FIVE_POINT_ONE, resolved.layout)
        // Declared order already matches canonical WAVEX order -> identity permutation.
        assertEquals(listOf(0, 1, 2, 3, 4, 5), resolved.permutation)
    }

    @Test
    fun `non-WAVEX declared 5_1 resolves to correct non-identity permutation`() {
        // File declares LS/RS BEFORE C/LFE -- a non-canonical but nameable order.
        val declared = listOf("MLFT", "MRGT", "LS  ", "RS  ", "C   ", "LFE ")
        val result = DsdiffChannelOrderResolver.resolve(declared)

        assertTrue(result is DsdiffChannelOrderResolution.Resolved)
        val resolved = result as DsdiffChannelOrderResolution.Resolved
        assertEquals(ChannelLayout.FIVE_POINT_ONE, resolved.layout)
        // fileIndex -> canonicalIndex: 0=L->0, 1=R->1, 2=LS->4, 3=RS->5, 4=C->2, 5=LFE->3
        assertEquals(listOf(0, 1, 4, 5, 2, 3), resolved.permutation)
    }

    @Test
    fun `WAVEX-order 3_0 resolves to THREE_POINT_ZERO with identity permutation`() {
        val declared = listOf("SLFT", "SRGT", "C   ")
        val result = DsdiffChannelOrderResolver.resolve(declared)

        assertTrue(result is DsdiffChannelOrderResolution.Resolved)
        val resolved = result as DsdiffChannelOrderResolution.Resolved
        assertEquals(ChannelLayout.THREE_POINT_ZERO, resolved.layout)
        assertEquals(listOf(0, 1, 2), resolved.permutation)
    }

    @Test
    fun `non-WAVEX declared 3_0 resolves to correct non-identity permutation`() {
        val declared = listOf("C   ", "SLFT", "SRGT")
        val result = DsdiffChannelOrderResolver.resolve(declared)

        assertTrue(result is DsdiffChannelOrderResolution.Resolved)
        val resolved = result as DsdiffChannelOrderResolution.Resolved
        assertEquals(ChannelLayout.THREE_POINT_ZERO, resolved.layout)
        // fileIndex -> canonicalIndex: 0=C->2, 1=L->0, 2=R->1
        assertEquals(listOf(2, 0, 1), resolved.permutation)
    }

    @Test
    fun `unknown 4CC refuses with LAYOUT_DECLARED_NONCANONICAL`() {
        val declared = listOf("SLFT", "SRGT", "ZZZZ")
        val result = DsdiffChannelOrderResolver.resolve(declared)

        assertTrue(result is DsdiffChannelOrderResolution.Refused)
        assertEquals(
            DsdiffChannelOrderCause.LAYOUT_DECLARED_NONCANONICAL,
            (result as DsdiffChannelOrderResolution.Refused).cause,
        )
    }

    @Test
    fun `duplicate role refuses with LAYOUT_DECLARED_NONCANONICAL`() {
        // Two L declarations (SLFT + MLFT), no R -- duplicate role, missing role.
        val declared = listOf("SLFT", "MLFT", "C   ")
        val result = DsdiffChannelOrderResolver.resolve(declared)

        assertTrue(result is DsdiffChannelOrderResolution.Refused)
        assertEquals(
            DsdiffChannelOrderCause.LAYOUT_DECLARED_NONCANONICAL,
            (result as DsdiffChannelOrderResolution.Refused).cause,
        )
    }

    @Test
    fun `missing role -- 5-channel count has no downmix target, resolves to null`() {
        // Valid roles but only 5 of the 6 required 5_1 roles (LFE omitted). 5 is NOT
        // a downmix-target count (3, 6) per the P0 count-gate -- this resolver has no
        // layout at count 5 to either witness or refuse, so it defers (null), exactly
        // as it would for stereo/mono.
        val declared = listOf("SLFT", "SRGT", "C   ", "LS  ", "RS  ")
        val result = DsdiffChannelOrderResolver.resolve(declared)

        assertNull(result)
    }

    // ---- P0 REOPENED FIX: count-gate -- stereo/mono/non-downmix counts never refuse ----

    @Test
    fun `stereo declared order (SLFT,SRGT) resolves to null -- not Refused`() {
        // The regression: a spec-conformant STEREO DSDIFF file declaring its CHNL
        // roles must NOT be refused. 2 is not a downmix-target count.
        val declared = listOf("SLFT", "SRGT")
        assertNull(DsdiffChannelOrderResolver.resolve(declared))
    }

    @Test
    fun `stereo declared order (MLFT,MRGT) resolves to null -- not Refused`() {
        val declared = listOf("MLFT", "MRGT")
        assertNull(DsdiffChannelOrderResolver.resolve(declared))
    }

    @Test
    fun `mono declared order resolves to null -- not Refused`() {
        val declared = listOf("C   ")
        assertNull(DsdiffChannelOrderResolver.resolve(declared))
    }

    @Test
    fun `4-channel declared order resolves to null -- not a downmix-target count`() {
        val declared = listOf("SLFT", "SRGT", "LS  ", "RS  ")
        assertNull(DsdiffChannelOrderResolver.resolve(declared))
    }

    @Test
    fun `6-channel unknown-4CC still refuses -- downmix-target count behavior UNCHANGED`() {
        val declared = listOf("SLFT", "SRGT", "C   ", "LFE ", "ZZZZ", "RS  ")
        val result = DsdiffChannelOrderResolver.resolve(declared)

        assertTrue(result is DsdiffChannelOrderResolution.Refused)
        assertEquals(
            DsdiffChannelOrderCause.LAYOUT_DECLARED_NONCANONICAL,
            (result as DsdiffChannelOrderResolution.Refused).cause,
        )
    }

    @Test
    fun `6-channel wrong role-set still refuses -- downmix-target count behavior UNCHANGED`() {
        // 6 valid, distinct roles but not the 5_1 {L,R,C,LFE,LS,RS} set (two LFE, no C).
        val declared = listOf("SLFT", "SRGT", "LFE ", "LFE ", "LS  ", "RS  ")
        val result = DsdiffChannelOrderResolver.resolve(declared)

        assertTrue(result is DsdiffChannelOrderResolution.Refused)
        assertEquals(
            DsdiffChannelOrderCause.LAYOUT_DECLARED_NONCANONICAL,
            (result as DsdiffChannelOrderResolution.Refused).cause,
        )
    }

    @Test
    fun `mixed unrecognized role-set at a recognized count refuses`() {
        // 3 valid, distinct roles but not the {L,R,C} set required for 3_0.
        val declared = listOf("SLFT", "LFE ", "LS  ")
        val result = DsdiffChannelOrderResolver.resolve(declared)

        assertTrue(result is DsdiffChannelOrderResolution.Refused)
        assertEquals(
            DsdiffChannelOrderCause.LAYOUT_DECLARED_NONCANONICAL,
            (result as DsdiffChannelOrderResolution.Refused).cause,
        )
    }
}
