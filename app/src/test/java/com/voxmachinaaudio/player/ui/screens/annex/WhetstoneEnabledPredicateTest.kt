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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for [whetstoneEnabled], [admittedPairsIncludeSubThirtyTwo],
 * and [autoResolvesToS32].
 *
 * Rite of the Whetstone Unbound — Gate B (pure predicate proof).
 *
 * **Coverage:**
 * - I-BP-at-UI invariant: `!annexActive` → `false` regardless of depth/source.
 * - Wide explicit depth < 32 → enabled.
 * - Wide explicit depth == 32 → not enabled.
 * - Auto + live sub-32 source (resolves sub-32) → enabled.
 * - Auto + 32-bit source with 32-bit admitted depth → not enabled (autoResolvesToS32).
 * - Auto + no source + DAC has sub-32 depth → enabled (capability heuristic).
 * - Auto + no source + DAC all-≥32 depths → not enabled (capability heuristic).
 *
 * No mocks — real [AdmittedPairs] constructed via [computeAdmittedPairs].
 * Does NOT cover Consignment-reel S32 parity (Gate C).
 */
class WhetstoneEnabledPredicateTest {

    // ── Fixture helpers ────────────────────────────────────────────────────────

    /**
     * Minimal PCM descriptor profile. [bitResolution] is the EFFECTIVE depth (the same
     * convention as the engine: S24_IN_32 → 24, not 32).
     */
    private fun pcmProfile(
        bitResolution: Int,
        sampleRates: Set<Int> = setOf(44_100, 96_000),
    ): DescriptorProfile = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 1,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = bitResolution / 8,
        bitResolution = bitResolution,
        maxPacketSize = 1024,
        sampleRates = sampleRates,
        endpointInterval = 1,
        vendorId = 0x1234,
        productId = 0x5678,
    )

    /** Admitted pairs for a single-depth DAC. */
    private fun admittedFor(vararg depths: Int): AdmittedPairs =
        computeAdmittedPairs(depths.map { pcmProfile(it) })

    // ── I-BP-at-UI: annexActive = false → always false ─────────────────────

    @Test
    fun `annexActive false returns false regardless of the Wide depth`() {
        assertFalse(
            "I-BP-at-UI: annexActive=false must return false — BP excluded by construction",
            whetstoneEnabled(
                annexActive = false,
                underWide = true, wideOutputDepthBits = 16,          // Wide explicit sub-32 depth
                sourceBitDepthBits = 24,
                admitted = admittedFor(16, 24),
            ),
        )
    }

    @Test
    fun `annexActive false returns false with no source and sub-32 admitted`() {
        assertFalse(
            "I-BP-at-UI: annexActive=false must return false even with sub-32 capable DAC",
            whetstoneEnabled(
                annexActive = false,
                underWide = false, wideOutputDepthBits = null,
                sourceBitDepthBits = null,
                admitted = admittedFor(16, 24),
            ),
        )
    }

    // ── Wide explicit depth ─────────────────────────────────────────────────────

    @Test
    fun `Wide explicit depth 16 (sub-32) returns true`() {
        assertTrue(
            "Wide explicit 16-bit depth is sub-32 — Burr is effective; chips must be enabled",
            whetstoneEnabled(
                annexActive = true,
                underWide = true, wideOutputDepthBits = 16,
                sourceBitDepthBits = 24,
                admitted = admittedFor(16, 24),
            ),
        )
    }

    @Test
    fun `Wide explicit depth 24 (sub-32) returns true`() {
        assertTrue(
            "Wide explicit 24-bit depth is sub-32 — Burr is effective; chips must be enabled",
            whetstoneEnabled(
                annexActive = true,
                underWide = true, wideOutputDepthBits = 24,
                sourceBitDepthBits = 24,
                admitted = admittedFor(24),
            ),
        )
    }

    @Test
    fun `Wide explicit depth 32 returns false`() {
        assertFalse(
            "Wide explicit 32-bit depth: packer never dithers at S32 (§PK1) — chips must be disabled",
            whetstoneEnabled(
                annexActive = true,
                underWide = true, wideOutputDepthBits = 32,
                sourceBitDepthBits = 24,
                admitted = admittedFor(24, 32),
            ),
        )
    }

    // ── Auto + live source ─────────────────────────────────────────────────────

    @Test
    fun `Auto with 24-bit source on sub-32-only DAC returns true`() {
        // autoResolvesToS32 returns false: DAC has sub-32 depths and source is 24 (not ≥32).
        assertTrue(
            "Auto + 24-bit source + sub-32 DAC: Auto would resolve sub-32 — chips enabled",
            whetstoneEnabled(
                annexActive = true,
                underWide = false, wideOutputDepthBits = null,
                sourceBitDepthBits = 24,
                admitted = admittedFor(16, 24),
            ),
        )
    }

    @Test
    fun `Auto with 32-bit source on DAC advertising 32-bit returns false`() {
        // autoResolvesToS32 returns true: source ≥32 AND admitted has 32-bit depth.
        assertFalse(
            "Auto + 32-bit source + 32-bit admitted: tight-pack would pick S32 — chips disabled",
            whetstoneEnabled(
                annexActive = true,
                underWide = false, wideOutputDepthBits = null,
                sourceBitDepthBits = 32,
                admitted = admittedFor(32),
            ),
        )
    }

    @Test
    fun `Auto with 32-bit source on mixed DAC (24 and 32-bit) returns false`() {
        // autoResolvesToS32: source ≥32 AND admitted has 32-bit → tight-pack selects 32.
        assertFalse(
            "Auto + 32-bit source + mixed DAC: tight-pack prefers S32 for S32 source — chips disabled",
            whetstoneEnabled(
                annexActive = true,
                underWide = false, wideOutputDepthBits = null,
                sourceBitDepthBits = 32,
                admitted = admittedFor(24, 32),
            ),
        )
    }

    @Test
    fun `Auto with 16-bit source on mixed DAC (16 and 32-bit) returns true`() {
        // autoResolvesToS32: source < 32, so tight-pack would prefer the 16-bit alt.
        assertTrue(
            "Auto + 16-bit source + mixed DAC: tight-pack prefers S16 — chips enabled",
            whetstoneEnabled(
                annexActive = true,
                underWide = false, wideOutputDepthBits = null,
                sourceBitDepthBits = 16,
                admitted = admittedFor(16, 32),
            ),
        )
    }

    // ── Auto + no live source: capability heuristic ───────────────────────────

    @Test
    fun `Auto no source DAC with sub-32 admitted returns true`() {
        assertTrue(
            "No source + sub-32 admitted: capability heuristic enables chips (accepted soft-corner)",
            whetstoneEnabled(
                annexActive = true,
                underWide = false, wideOutputDepthBits = null,
                sourceBitDepthBits = null,
                admitted = admittedFor(16, 24),
            ),
        )
    }

    @Test
    fun `Auto no source DAC with only 32-bit admitted returns false`() {
        assertFalse(
            "No source + all-≥32 admitted: capability heuristic disables chips (no sub-32 possible)",
            whetstoneEnabled(
                annexActive = true,
                underWide = false, wideOutputDepthBits = null,
                sourceBitDepthBits = null,
                admitted = admittedFor(32),
            ),
        )
    }

    // ── admittedPairsIncludeSubThirtyTwo standalone ───────────────────────────

    @Test
    fun `admittedPairsIncludeSubThirtyTwo true when any depth is sub-32`() {
        assertTrue(admittedPairsIncludeSubThirtyTwo(admittedFor(16, 32)))
    }

    @Test
    fun `admittedPairsIncludeSubThirtyTwo false when all depths are 32 or above`() {
        assertFalse(admittedPairsIncludeSubThirtyTwo(admittedFor(32)))
    }

    // ── autoResolvesToS32 standalone ──────────────────────────────────────────

    @Test
    fun `autoResolvesToS32 true when no sub-32 depth admitted (all alts are 32-bit)`() {
        assertTrue(
            "All alts ≥32: Auto must land ≥32 regardless of source",
            autoResolvesToS32(sourceBitDepthBits = 16, admitted = admittedFor(32)),
        )
    }

    @Test
    fun `autoResolvesToS32 true for 32-bit source on DAC with 32-bit admitted`() {
        assertTrue(
            "Source ≥32 + 32-bit admitted: tight-pack selects S32",
            autoResolvesToS32(sourceBitDepthBits = 32, admitted = admittedFor(24, 32)),
        )
    }

    @Test
    fun `autoResolvesToS32 false for 24-bit source on sub-32-only DAC`() {
        assertFalse(
            "Source < 32 + sub-32 only DAC: tight-pack cannot prefer S32",
            autoResolvesToS32(sourceBitDepthBits = 24, admitted = admittedFor(16, 24)),
        )
    }

    @Test
    fun `autoResolvesToS32 false for 16-bit source on mixed DAC`() {
        assertFalse(
            "Source 16-bit + mixed DAC: tight-pack prefers 16-bit alt",
            autoResolvesToS32(sourceBitDepthBits = 16, admitted = admittedFor(16, 32)),
        )
    }

    @Test
    fun `autoResolvesToS32 false for 24-bit source on mixed 24-and-32 DAC`() {
        // The "sub-32 source, mixed DAC" boundary (Logis Gate-B P2): source 24-bit with both
        // 24 and 32 admitted — tight-pack prefers the matching 24-bit alt, so Auto lands sub-32
        // and the Burr is effective → chip enabled (autoResolvesToS32 = false).
        assertFalse(
            "Source 24-bit + DAC advertising 24 and 32: tight-pack prefers the matching 24-bit alt",
            autoResolvesToS32(sourceBitDepthBits = 24, admitted = admittedFor(24, 32)),
        )
    }
}
