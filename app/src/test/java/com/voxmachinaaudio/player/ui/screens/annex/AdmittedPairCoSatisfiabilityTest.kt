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
import com.voxmachinaaudio.player.audio.SyncType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure JVM unit tests for AdmittedPairCoSatisfiability — the §4b grey-out / conflict logic.
 *
 * **Test DAC topology (three PCM alts):**
 *
 * ```
 *   Alt 1 — 16-bit — 44.1k, 48k, 96k
 *   Alt 2 — 24-bit — 44.1k, 48k, 88.2k, 96k, 192k
 *   Alt 3 — 32-bit — 96k, 192k
 *   Alt 4 — DSD    — 2.8224M (excluded from PCM co-satisfaction)
 * ```
 *
 * Admitted pairs:
 *   (44100, 16), (48000, 16), (96000, 16)
 *   (44100, 24), (48000, 24), (88200, 24), (96000, 24), (192000, 24)
 *   (96000, 32), (192000, 32)
 *
 * Rite of the Artificer's Annex — Gate C (§4b, single-source-of-truth, co-satisfaction).
 */
class AdmittedPairCoSatisfiabilityTest {

    // ── Test fixtures ──────────────────────────────────────────────────────────

    private fun pcmProfile(
        alternateSetting: Int,
        bitResolution: Int,
        rates: Set<Int>,
    ) = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = alternateSetting,
        endpointAddress = 0x81,
        feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = bitResolution / 8,
        bitResolution = bitResolution,
        maxPacketSize = 512,
        sampleRates = rates,
        formatType = DescriptorProfile.FORMAT_TYPE_PCM,
    )

    private fun dsdProfile(
        alternateSetting: Int,
        rates: Set<Int>,
    ) = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = alternateSetting,
        endpointAddress = 0x81,
        feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 32,
        maxPacketSize = 512,
        sampleRates = rates,
        formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,  // DSD
    )

    // Three PCM alts + one DSD alt.
    private val profiles = listOf(
        pcmProfile(1, 16, setOf(44_100, 48_000, 96_000)),
        pcmProfile(2, 24, setOf(44_100, 48_000, 88_200, 96_000, 192_000)),
        pcmProfile(3, 32, setOf(96_000, 192_000)),
        dsdProfile(4, setOf(2_822_400)),
    )

    private val admitted = computeAdmittedPairs(profiles)

    // ── computeAdmittedPairs ──────────────────────────────────────────────────

    @Test
    fun `computeAdmittedPairs excludes DSD alts`() {
        // DSD rate 2822400 must not appear in any pair
        assert(admitted.pairs.none { (r, _) -> r == 2_822_400 }) {
            "DSD rate 2822400 leaked into admitted pairs: ${admitted.pairs}"
        }
    }

    @Test
    fun `computeAdmittedPairs advertisedRates sorted ascending`() {
        assertEquals(
            listOf(44_100, 48_000, 88_200, 96_000, 192_000),
            admitted.advertisedRates,
        )
    }

    @Test
    fun `computeAdmittedPairs advertisedDepths sorted ascending`() {
        assertEquals(
            listOf(16, 24, 32),
            admitted.advertisedDepths,
        )
    }

    @Test
    fun `computeAdmittedPairs empty profiles produces empty result`() {
        val empty = computeAdmittedPairs(emptyList())
        assertEquals(emptyList<Pair<Int, Int>>(), empty.pairs)
        assertEquals(emptyList<Int>(), empty.advertisedRates)
        assertEquals(emptyList<Int>(), empty.advertisedDepths)
    }

    @Test
    fun `computeAdmittedPairs DSD-only profiles produces empty result`() {
        val dsdOnly = computeAdmittedPairs(listOf(dsdProfile(1, setOf(2_822_400, 5_644_800))))
        assertEquals(emptyList<Pair<Int, Int>>(), dsdOnly.pairs)
    }

    // ── enabledRates ──────────────────────────────────────────────────────────

    @Test
    fun `enabledRates null depth returns all advertised rates`() {
        val result = enabledRates(admitted, chosenDepth = null)
        assertEquals(setOf(44_100, 48_000, 88_200, 96_000, 192_000), result)
    }

    @Test
    fun `enabledRates depth 16 returns only rates carried by 16-bit alt`() {
        val result = enabledRates(admitted, chosenDepth = 16)
        // Alt 1: 44.1k, 48k, 96k
        assertEquals(setOf(44_100, 48_000, 96_000), result)
    }

    @Test
    fun `enabledRates depth 24 returns all rates carried by 24-bit alt`() {
        val result = enabledRates(admitted, chosenDepth = 24)
        assertEquals(setOf(44_100, 48_000, 88_200, 96_000, 192_000), result)
    }

    @Test
    fun `enabledRates depth 32 returns only rates carried by 32-bit alt`() {
        val result = enabledRates(admitted, chosenDepth = 32)
        assertEquals(setOf(96_000, 192_000), result)
    }

    @Test
    fun `enabledRates unknown depth returns empty`() {
        // No alt has 20-bit — should produce empty set
        val result = enabledRates(admitted, chosenDepth = 20)
        assertEquals(emptySet<Int>(), result)
    }

    // ── enabledDepths ─────────────────────────────────────────────────────────

    @Test
    fun `enabledDepths null rate returns all advertised depths`() {
        val result = enabledDepths(admitted, chosenRate = null)
        assertEquals(setOf(16, 24, 32), result)
    }

    @Test
    fun `enabledDepths 44100 returns 16 and 24 only`() {
        // Only alt 1 (16b) and alt 2 (24b) carry 44.1k
        val result = enabledDepths(admitted, chosenRate = 44_100)
        assertEquals(setOf(16, 24), result)
    }

    @Test
    fun `enabledDepths 96000 returns all three depths`() {
        // All three PCM alts carry 96k
        val result = enabledDepths(admitted, chosenRate = 96_000)
        assertEquals(setOf(16, 24, 32), result)
    }

    @Test
    fun `enabledDepths 192000 returns 24 and 32 only`() {
        // Only alt 2 (24b) and alt 3 (32b) carry 192k
        val result = enabledDepths(admitted, chosenRate = 192_000)
        assertEquals(setOf(24, 32), result)
    }

    @Test
    fun `enabledDepths 88200 returns 24 only`() {
        // Only alt 2 (24b) carries 88.2k
        val result = enabledDepths(admitted, chosenRate = 88_200)
        assertEquals(setOf(24), result)
    }

    @Test
    fun `enabledDepths unknown rate returns empty`() {
        val result = enabledDepths(admitted, chosenRate = 384_000)
        assertEquals(emptySet<Int>(), result)
    }

    // ── resolveDepthAfterRateChange (rate → depth orphan check) ──────────────

    @Test
    fun `resolveDepthAfterRateChange retains depth when co-satisfiable`() {
        // Staging 96k with current depth 16 — alt 1 carries (96k, 16) → ok
        val result = resolveDepthAfterRateChange(admitted, newRate = 96_000, currentDepth = 16)
        assertEquals(16, result)
    }

    @Test
    fun `resolveDepthAfterRateChange reverts depth to null when orphaned`() {
        // Staging 88.2k with current depth 16 — no alt carries (88.2k, 16) → revert
        val result = resolveDepthAfterRateChange(admitted, newRate = 88_200, currentDepth = 16)
        assertNull(result)
    }

    @Test
    fun `resolveDepthAfterRateChange null currentDepth returns null unchanged`() {
        val result = resolveDepthAfterRateChange(admitted, newRate = 88_200, currentDepth = null)
        assertNull(result)
    }

    @Test
    fun `resolveDepthAfterRateChange 192k orphans 16-bit depth`() {
        // No alt carries (192k, 16) — revert depth to null
        val result = resolveDepthAfterRateChange(admitted, newRate = 192_000, currentDepth = 16)
        assertNull(result)
    }

    @Test
    fun `resolveDepthAfterRateChange 192k retains 24-bit depth`() {
        // Alt 2 carries (192k, 24) → ok
        val result = resolveDepthAfterRateChange(admitted, newRate = 192_000, currentDepth = 24)
        assertEquals(24, result)
    }

    // ── resolveRateAfterDepthChange (depth → rate orphan check) ──────────────

    @Test
    fun `resolveRateAfterDepthChange retains rate when co-satisfiable`() {
        // Staging depth 32 with current rate 96k — alt 3 carries (96k, 32) → ok
        val result = resolveRateAfterDepthChange(admitted, newDepth = 32, currentRate = 96_000)
        assertEquals(96_000, result)
    }

    @Test
    fun `resolveRateAfterDepthChange reverts rate to null when orphaned`() {
        // Staging depth 16 with current rate 192k — no alt carries (192k, 16) → revert
        val result = resolveRateAfterDepthChange(admitted, newDepth = 16, currentRate = 192_000)
        assertNull(result)
    }

    @Test
    fun `resolveRateAfterDepthChange null currentRate returns null unchanged`() {
        val result = resolveRateAfterDepthChange(admitted, newDepth = 16, currentRate = null)
        assertNull(result)
    }

    @Test
    fun `resolveRateAfterDepthChange depth 32 orphans 44100`() {
        // No alt carries (44100, 32) — revert rate to null
        val result = resolveRateAfterDepthChange(admitted, newDepth = 32, currentRate = 44_100)
        assertNull(result)
    }

    @Test
    fun `resolveRateAfterDepthChange depth 24 retains all rates`() {
        // Alt 2 carries 44.1k, 48k, 88.2k, 96k, 192k at 24-bit — all rates retained
        for (rate in listOf(44_100, 48_000, 88_200, 96_000, 192_000)) {
            val result = resolveRateAfterDepthChange(admitted, newDepth = 24, currentRate = rate)
            assertEquals("rate $rate should be retained when depth→24", rate, result)
        }
    }
}
