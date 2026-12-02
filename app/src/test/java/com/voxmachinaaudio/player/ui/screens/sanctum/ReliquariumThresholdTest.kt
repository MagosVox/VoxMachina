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

package com.voxmachinaaudio.player.ui.screens.sanctum

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the Reaching Hand Threshold Page pure bit-math functions.
 *
 * All functions under test ([dotPopcount], [isDotFresh], [sigilAlphaForBitmap],
 * [isFullyDiscovered], [isReachingHandPagePresent]) are pure Kotlin — no Android
 * framework, no Compose, no mocks. Tests exercise REAL production code per Law XXV.
 *
 * Axes verified:
 *   - 12-bit bitmap OR / popcount / set-once semantics
 *   - Fresh-vs-repeat detection
 *   - Opacity = popcount / 12 mapping at boundary and intermediate values
 *   - Page-present predicate (xxviiiUnlocked OR DEBUG compile-time constant)
 *
 * Rite of the Reaching Hand — Gate 2.
 */
class ReliquariumThresholdTest {

    // ── dotPopcount ──────────────────────────────────────────────────────────────

    @Test
    fun `dotPopcount — zero bitmap returns 0`() {
        assertEquals(0, dotPopcount(0))
    }

    @Test
    fun `dotPopcount — all twelve bits set returns 12`() {
        assertEquals(12, dotPopcount(0xFFF))
    }

    @Test
    fun `dotPopcount — single bit set returns 1`() {
        for (bit in 0..11) {
            assertEquals("bit $bit", 1, dotPopcount(1 shl bit))
        }
    }

    @Test
    fun `dotPopcount — six bits set returns 6`() {
        // bits 0,2,4,6,8,10 = 0x555
        val bitmap = 0b010101010101
        assertEquals(6, dotPopcount(bitmap))
    }

    @Test
    fun `dotPopcount — eleven bits set returns 11`() {
        // 0xFFF with bit 7 cleared = 0xFF7F & 0xFFF = 0xF7F
        val bitmap = 0xFFF and (1 shl 7).inv()
        assertEquals(11, dotPopcount(bitmap))
    }

    // ── isDotFresh ───────────────────────────────────────────────────────────────

    @Test
    fun `isDotFresh — bit 0 is fresh on empty bitmap`() {
        assertTrue(isDotFresh(0, 0))
    }

    @Test
    fun `isDotFresh — bit 0 is NOT fresh once set`() {
        assertFalse(isDotFresh(1, 0))  // bit 0 set → 0b1
    }

    @Test
    fun `isDotFresh — each bit is fresh before being set, not fresh after`() {
        for (bitIndex in 0..11) {
            val before = 0
            val after = 1 shl bitIndex
            assertTrue("bit $bitIndex should be fresh before", isDotFresh(before, bitIndex))
            assertFalse("bit $bitIndex should NOT be fresh after", isDotFresh(after, bitIndex))
        }
    }

    @Test
    fun `isDotFresh — fully discovered bitmap has no fresh bits`() {
        val full = 0xFFF
        for (bitIndex in 0..11) {
            assertFalse("bit $bitIndex should not be fresh on full bitmap", isDotFresh(full, bitIndex))
        }
    }

    @Test
    fun `isDotFresh — re-touching a set bit returns false (no-op guard)`() {
        // Bits 0 and 5 already set
        val bitmap = (1 shl 0) or (1 shl 5)
        assertFalse(isDotFresh(bitmap, 0))
        assertFalse(isDotFresh(bitmap, 5))
        // Bit 3 not yet set
        assertTrue(isDotFresh(bitmap, 3))
    }

    // ── sigilAlphaForBitmap ──────────────────────────────────────────────────────

    @Test
    fun `sigilAlphaForBitmap — zero bitmap yields 0f`() {
        assertEquals(0f, sigilAlphaForBitmap(0), 0.001f)
    }

    @Test
    fun `sigilAlphaForBitmap — full bitmap yields 1f`() {
        assertEquals(1f, sigilAlphaForBitmap(0xFFF), 0.001f)
    }

    @Test
    fun `sigilAlphaForBitmap — one dot gives popcount 1 over 12`() {
        val expected = 1f / 12f
        assertEquals(expected, sigilAlphaForBitmap(1), 0.001f)
    }

    @Test
    fun `sigilAlphaForBitmap — six dots gives 0_5f`() {
        // bits 0,2,4,6,8,10 set = popcount 6
        val bitmap = 0b010101010101
        assertEquals(0.5f, sigilAlphaForBitmap(bitmap), 0.001f)
    }

    @Test
    fun `sigilAlphaForBitmap — eleven dots gives 11 over 12`() {
        val bitmap = 0xFFF and (1 shl 11).inv()  // all except bit 11
        val expected = 11f / 12f
        assertEquals(expected, sigilAlphaForBitmap(bitmap), 0.001f)
    }

    @Test
    fun `sigilAlphaForBitmap — alpha is monotonically non-decreasing as dots are added`() {
        var bitmap = 0
        var previousAlpha = -1f
        for (bitIndex in 0..11) {
            bitmap = bitmap or (1 shl bitIndex)
            val alpha = sigilAlphaForBitmap(bitmap)
            assertTrue(
                "alpha should increase at bit $bitIndex: previous=$previousAlpha, current=$alpha",
                alpha > previousAlpha,
            )
            previousAlpha = alpha
        }
    }

    // ── isFullyDiscovered ────────────────────────────────────────────────────────

    @Test
    fun `isFullyDiscovered — zero bitmap returns false`() {
        assertFalse(isFullyDiscovered(0))
    }

    @Test
    fun `isFullyDiscovered — full bitmap 0xFFF returns true`() {
        assertTrue(isFullyDiscovered(0xFFF))
    }

    @Test
    fun `isFullyDiscovered — eleven bits returns false`() {
        val almostFull = 0xFFF and (1 shl 5).inv()
        assertFalse(isFullyDiscovered(almostFull))
    }

    @Test
    fun `isFullyDiscovered — each single-bit-missing bitmap returns false`() {
        for (bitIndex in 0..11) {
            val bitmap = 0xFFF and (1 shl bitIndex).inv()
            assertFalse("missing bit $bitIndex should not be fully discovered", isFullyDiscovered(bitmap))
        }
    }

    // ── OR / set-once monotonic semantics (simulated store) ─────────────────────

    @Test
    fun `OR semantics — bits accumulate monotonically and never clear`() {
        var bitmap = 0
        for (bitIndex in 0..11) {
            val beforePopcount = dotPopcount(bitmap)
            bitmap = bitmap or (1 shl bitIndex)
            val afterPopcount = dotPopcount(bitmap)
            assertEquals("popcount should grow by 1 at step $bitIndex", beforePopcount + 1, afterPopcount)
        }
        assertEquals(12, dotPopcount(bitmap))
        assertTrue(isFullyDiscovered(bitmap))
    }

    @Test
    fun `OR semantics — ORing same bit twice leaves popcount unchanged`() {
        val bitmap = 1 shl 3
        val afterRetry = bitmap or (1 shl 3)
        assertEquals(dotPopcount(bitmap), dotPopcount(afterRetry))
    }

    // ── Page-present predicate ───────────────────────────────────────────────────
    //
    // The debug visibility bypass (`|| BuildConfig.DEBUG`) was removed 2026-06-27:
    // page VII is present iff xxviiiUnlocked, in EVERY build variant (debug, CI,
    // release). The predicate is now build-variant-independent, so the assertions
    // below hold unconditionally — no BuildConfig guard required.

    @Test
    fun `isReachingHandPagePresent — false when xxviiiUnlocked=false`() {
        // No debug bypass: page is absent whenever the genuine unlock requisites
        // (sanctumUnlocked && firstAuguryFired) are unmet — in every variant.
        assertFalse(isReachingHandPagePresent(xxviiiUnlocked = false))
    }

    @Test
    fun `isReachingHandPagePresent — true when xxviiiUnlocked=true`() {
        assertTrue(isReachingHandPagePresent(xxviiiUnlocked = true))
    }

    @Test
    fun `isReachingHandPagePresent — true is idempotent`() {
        // Already-true stays true; the predicate is now a pure pass-through of
        // xxviiiUnlocked (no bypass term to perturb it).
        assertTrue(isReachingHandPagePresent(xxviiiUnlocked = true))
    }

    // ── opacity = popcount / 12 mapping spot-check ────────────────────────────────

    @Test
    fun `opacity mapping — popcount 3 gives 0_25f`() {
        // bits 0,1,2 set
        val bitmap = 0b111
        assertEquals(3f / 12f, sigilAlphaForBitmap(bitmap), 0.001f)
    }

    @Test
    fun `opacity mapping — popcount 9 gives 0_75f`() {
        // bits 0–8 set = 0b111111111
        val bitmap = (1 shl 9) - 1
        assertEquals(9f / 12f, sigilAlphaForBitmap(bitmap), 0.001f)
    }

    // ── clockFaceOffset ──────────────────────────────────────────────────────────
    //
    // Bit 0 = 12 o'clock: x ≈ 0 (sin 0° = 0), y negative (−cos 0° = −0.5f, up).
    // Bit 3 = 3 o'clock: x positive (sin 90° = +0.5f, right), y ≈ 0.
    // Bit 6 = 6 o'clock: x ≈ 0 (sin 180° ≈ 0), y positive (−cos 180° = +0.5f, down).
    // Bit 9 = 9 o'clock: x negative (sin 270° = −0.5f, left), y ≈ 0.
    // All twelve offsets are geometrically distinct.

    @Test
    fun `clockFaceOffset — bit 0 is 12 o'clock, x near 0 and y negative`() {
        val (x, y) = clockFaceOffset(0)
        assertEquals("x at 12 o'clock should be ~0", 0f, x, 0.001f)
        assertTrue("y at 12 o'clock should be negative (upward)", y < 0f)
        assertEquals("y magnitude at 12 o'clock = 0.5", -0.5f, y, 0.001f)
    }

    @Test
    fun `clockFaceOffset — bit 3 is 3 o'clock, x positive and y near 0`() {
        val (x, y) = clockFaceOffset(3)
        assertTrue("x at 3 o'clock should be positive (rightward)", x > 0f)
        assertEquals("x magnitude at 3 o'clock = 0.5", 0.5f, x, 0.001f)
        assertEquals("y at 3 o'clock should be ~0", 0f, y, 0.001f)
    }

    @Test
    fun `clockFaceOffset — bit 6 is 6 o'clock, x near 0 and y positive`() {
        val (x, y) = clockFaceOffset(6)
        assertEquals("x at 6 o'clock should be ~0", 0f, x, 0.001f)
        assertTrue("y at 6 o'clock should be positive (downward)", y > 0f)
        assertEquals("y magnitude at 6 o'clock = 0.5", 0.5f, y, 0.001f)
    }

    @Test
    fun `clockFaceOffset — bit 9 is 9 o'clock, x negative and y near 0`() {
        val (x, y) = clockFaceOffset(9)
        assertTrue("x at 9 o'clock should be negative (leftward)", x < 0f)
        assertEquals("x magnitude at 9 o'clock = 0.5", -0.5f, x, 0.001f)
        assertEquals("y at 9 o'clock should be ~0", 0f, y, 0.001f)
    }

    @Test
    fun `clockFaceOffset — all twelve offsets are distinct`() {
        val offsets = (0..11).map { clockFaceOffset(it) }
        // Every (x, y) pair must be unique — no two clock-face positions coincide.
        val distinctCount = offsets.toSet().size
        assertEquals(
            "All 12 clockFaceOffset results must be distinct (got $distinctCount unique)",
            12,
            distinctCount,
        )
    }
}
