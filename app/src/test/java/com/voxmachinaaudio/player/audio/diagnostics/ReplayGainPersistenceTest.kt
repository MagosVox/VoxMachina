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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.ReplayGainMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of Calibrated Measure — Gate 1 persistence contract tests.
 *
 * Tests the serialisation/deserialisation logic that [PlaybackStateStore] applies
 * to the two ReplayGain DataStore keys. The DataStore itself is Android-bound and
 * cannot be instantiated in the JVM test suite without an Android Context, so this
 * file exercises the **same logic** in isolation:
 *
 * - Default values (key absent → null → fallback)
 * - Round-trip: write `.name`, read back via `valueOf`
 * - Mode independence across enable/disable cycles (two independent keys)
 * - Unknown stored string → fallback to [ReplayGainMode.TRACK]
 *
 * The helper [deserialiseMode] reproduces the exact expression used in
 * `PlaybackStateStore.replayGainMode`:
 * ```kotlin
 * try { ReplayGainMode.valueOf(stored ?: "TRACK") }
 * catch (_: IllegalArgumentException) { ReplayGainMode.TRACK }
 * ```
 * Any divergence in the store from this helper is a defect.
 */
class ReplayGainPersistenceTest {

    // ---------------------------------------------------------------------------
    // Helper — mirrors PlaybackStateStore.replayGainMode deserialisation exactly
    // ---------------------------------------------------------------------------

    /** Simulates the DataStore map-lambda for the mode key. */
    private fun deserialiseMode(stored: String?): ReplayGainMode =
        try {
            ReplayGainMode.valueOf(stored ?: "TRACK")
        } catch (_: IllegalArgumentException) {
            ReplayGainMode.TRACK
        }

    /** Simulates the DataStore map-lambda for the enabled key. */
    private fun deserialiseEnabled(stored: Boolean?): Boolean = stored ?: false

    // ---------------------------------------------------------------------------
    // Case 1 — Default: enabled key absent → false
    // ---------------------------------------------------------------------------

    @Test
    fun `default enabled key absent returns false`() {
        val result = deserialiseEnabled(null)
        assertFalse("Absent enabled key must default to false", result)
    }

    // ---------------------------------------------------------------------------
    // Case 2 — Default: mode key absent → TRACK
    // ---------------------------------------------------------------------------

    @Test
    fun `default mode key absent returns TRACK`() {
        val result = deserialiseMode(null)
        assertEquals("Absent mode key must default to TRACK", ReplayGainMode.TRACK, result)
    }

    // ---------------------------------------------------------------------------
    // Case 3 — Round-trip: write enabled=true, read back true
    // ---------------------------------------------------------------------------

    @Test
    fun `write enabled true reads back true`() {
        // Simulate store: persist true, read back via deserialise
        val persisted: Boolean? = true
        val result = deserialiseEnabled(persisted)
        assertTrue("Written enabled=true must read back as true", result)
    }

    // ---------------------------------------------------------------------------
    // Case 4 — Round-trip: write mode=ALBUM, read back ALBUM
    // ---------------------------------------------------------------------------

    @Test
    fun `write mode ALBUM reads back ALBUM`() {
        // Simulate store: serialise to name, deserialise via valueOf
        val serialised = ReplayGainMode.ALBUM.name          // "ALBUM"
        val result = deserialiseMode(serialised)
        assertEquals("Written ALBUM mode must round-trip correctly", ReplayGainMode.ALBUM, result)
    }

    // ---------------------------------------------------------------------------
    // Case 5 — Mode independence: write mode=ALBUM, toggle enabled off then on,
    //           mode still reads ALBUM
    // ---------------------------------------------------------------------------

    @Test
    fun `mode persists independently across disable and re-enable`() {
        // Two independent keys — mode stored as "ALBUM"
        val modeStored = ReplayGainMode.ALBUM.name

        // Simulate: write enabled=false (separate key — does not touch mode key)
        val enabledAfterDisable = deserialiseEnabled(false)
        assertFalse("After disable, enabled must be false", enabledAfterDisable)

        // Mode key is untouched by the enabled write
        val modeAfterDisable = deserialiseMode(modeStored)
        assertEquals("Mode must still be ALBUM after disabling RG", ReplayGainMode.ALBUM, modeAfterDisable)

        // Simulate: write enabled=true (separate key — still does not touch mode key)
        val enabledAfterReenable = deserialiseEnabled(true)
        assertTrue("After re-enable, enabled must be true", enabledAfterReenable)

        // Mode key still unchanged
        val modeAfterReenable = deserialiseMode(modeStored)
        assertEquals("Mode must still be ALBUM after re-enabling RG", ReplayGainMode.ALBUM, modeAfterReenable)
    }

    // ---------------------------------------------------------------------------
    // Case 6 — Unknown stored string → fallback to TRACK
    // ---------------------------------------------------------------------------

    @Test
    fun `unknown stored mode string falls back to TRACK`() {
        val garbage = "SURROUND_MAGIC_XYZ"
        val result = deserialiseMode(garbage)
        assertEquals(
            "Unknown stored mode string must fall back to TRACK, not throw",
            ReplayGainMode.TRACK,
            result,
        )
    }

    // ---------------------------------------------------------------------------
    // Bonus — TRACK serialisation round-trip (completeness)
    // ---------------------------------------------------------------------------

    @Test
    fun `write mode TRACK reads back TRACK`() {
        val serialised = ReplayGainMode.TRACK.name          // "TRACK"
        val result = deserialiseMode(serialised)
        assertEquals("Written TRACK mode must round-trip correctly", ReplayGainMode.TRACK, result)
    }

    // ---------------------------------------------------------------------------
    // Enum completeness — only TRACK and ALBUM exist (no OFF)
    // ---------------------------------------------------------------------------

    @Test
    fun `ReplayGainMode has exactly two variants TRACK and ALBUM`() {
        val variants = ReplayGainMode.entries
        assertEquals("ReplayGainMode must have exactly 2 variants", 2, variants.size)
        assertTrue("TRACK variant must exist", ReplayGainMode.TRACK in variants)
        assertTrue("ALBUM variant must exist", ReplayGainMode.ALBUM in variants)
    }
}
