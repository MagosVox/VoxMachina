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

package com.voxmachinaaudio.player.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [unanimousOrNull] (Rite of the Album Charta — Gate A #2).
 *
 * Proves AC-I1 (truthful absence: conflicting non-blank values collapse to `null`, never a
 * representative-track guess) and AC-I2 (lenient agreement: blank/untagged tracks do not
 * veto a row; only a genuine conflict does) against the pinned reducer contract (architect
 * [P1], Regent-ratified 2026-07-09): `isNullOrBlank` filter, `trim` before equality,
 * case-fold before equality, display the first non-blank AS-TAGGED (original-casing) value.
 *
 * Kept pure (no Compose, no Robolectric, no Android dependency) — plain-JVM per the Lean
 * Window / co-location discipline this reducer inherits.
 */
class AlbumChartaReductionTest {

    @Test
    fun `all tracks agree exactly returns the shared value`() {
        val values = listOf("CD", "CD", "CD")
        assertEquals("CD", values.unanimousOrNull())
    }

    @Test
    fun `whitespace-only values are treated as absent, not as a value or a conflict`() {
        val values = listOf("CD", "", "   ", "CD")
        assertEquals("CD", values.unanimousOrNull())
    }

    @Test
    fun `null values are treated as absent`() {
        val values = listOf("CD", null, "CD", null)
        assertEquals("CD", values.unanimousOrNull())
    }

    @Test
    fun `case-variant values collapse and display the first as-tagged casing`() {
        val values = listOf("CD", "cd", "Cd")
        assertEquals("CD", values.unanimousOrNull())
    }

    @Test
    fun `case-variant values display the first non-blank value in its original casing even when it is not first alphabetically`() {
        val values = listOf("cd", "CD")
        assertEquals("cd", values.unanimousOrNull())
    }

    @Test
    fun `leading or trailing whitespace around an agreeing value does not cause a false conflict`() {
        val values = listOf("Deluxe Edition", "  Deluxe Edition  ", "Deluxe Edition")
        assertEquals("Deluxe Edition", values.unanimousOrNull())
    }

    @Test
    fun `mixed-blank lenient agreement — a single tagged track among untagged siblings still yields the row`() {
        val values = listOf(null, "", "  ", "012345678905")
        assertEquals("012345678905", values.unanimousOrNull())
    }

    @Test
    fun `genuine conflict between two differing non-blank values returns null`() {
        val values = listOf("CD", "Vinyl")
        assertNull(values.unanimousOrNull())
    }

    @Test
    fun `genuine conflict amid otherwise-agreeing and blank values still returns null`() {
        val values = listOf("CAT-001", "CAT-001", null, "CAT-002")
        assertNull(values.unanimousOrNull())
    }

    @Test
    fun `empty iterable returns null`() {
        val values = emptyList<String?>()
        assertNull(values.unanimousOrNull())
    }

    @Test
    fun `all-blank iterable returns null`() {
        val values = listOf(null, "", "   ", null)
        assertNull(values.unanimousOrNull())
    }

    @Test
    fun `single non-blank value returns that value`() {
        val values = listOf("f4c8b8f0-1a2b-4c3d-9e8f-1234567890ab")
        assertEquals("f4c8b8f0-1a2b-4c3d-9e8f-1234567890ab", values.unanimousOrNull())
    }

    /**
     * Logis [P2] fixup: the displayed value is trimmed of surrounding whitespace (only the
     * comparison was trimmed before; the render used to keep the winner's raw padding).
     * Internal whitespace and original casing are still preserved — only leading/trailing
     * padding is stripped.
     */
    @Test
    fun `the surviving winner's surrounding whitespace is trimmed on display`() {
        val values = listOf(" CD ", "CD")
        assertEquals("CD", values.unanimousOrNull())
    }
}
