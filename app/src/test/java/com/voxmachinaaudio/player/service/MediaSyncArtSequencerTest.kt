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

package com.voxmachinaaudio.player.service

import com.voxmachinaaudio.player.service.MediaSyncArtSequencer.Plan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decision table for [MediaSyncArtSequencer] — Rite of the Risen Wire, Gate 6
 * (The Seamless Voice), stream-mechanics clave, item 2.
 *
 * The rule under pin: metadata never waits for art. One combined update when
 * the art is already in hand (or absent); metadata-first plus exactly one
 * later patch when it is not; a second fetch never starts while one for the
 * same URI is in flight; a landed fetch patches only if its URI is still the
 * current track's and a bitmap actually decoded.
 */
class MediaSyncArtSequencerTest {

    private val uri = "http://192.168.1.10:8200/AlbumArt/42.jpg"
    private val otherUri = "/data/user/0/app/cache/art/7.jpg"

    // ---- plan() ----

    @Test
    fun `no art uri is a single update regardless of in-flight state`() {
        assertEquals(Plan.SINGLE_UPDATE, MediaSyncArtSequencer.plan(null, memoized = false, fetchInFlightUri = null))
        assertEquals(Plan.SINGLE_UPDATE, MediaSyncArtSequencer.plan(null, memoized = false, fetchInFlightUri = uri))
    }

    @Test
    fun `memoized art is a single update — the pre-cure shape, no extra rebuild`() {
        assertEquals(Plan.SINGLE_UPDATE, MediaSyncArtSequencer.plan(uri, memoized = true, fetchInFlightUri = null))
        // Memo hit wins even over a stale in-flight marker for the same uri.
        assertEquals(Plan.SINGLE_UPDATE, MediaSyncArtSequencer.plan(uri, memoized = true, fetchInFlightUri = uri))
    }

    @Test
    fun `unmemoized art with no fetch in flight goes metadata-first and starts the fetch`() {
        assertEquals(
            Plan.METADATA_FIRST_START_FETCH,
            MediaSyncArtSequencer.plan(uri, memoized = false, fetchInFlightUri = null),
        )
    }

    @Test
    fun `unmemoized art with a fetch already in flight for the same uri joins it — never a double GET`() {
        assertEquals(
            Plan.METADATA_FIRST_JOIN_PENDING,
            MediaSyncArtSequencer.plan(uri, memoized = false, fetchInFlightUri = uri),
        )
    }

    @Test
    fun `unmemoized art with a fetch in flight for a DIFFERENT uri starts its own fetch — the track moved on`() {
        assertEquals(
            Plan.METADATA_FIRST_START_FETCH,
            MediaSyncArtSequencer.plan(uri, memoized = false, fetchInFlightUri = otherUri),
        )
    }

    // ---- shouldApplyPatch() ----

    @Test
    fun `patch applies when the fetched uri is still current and a bitmap decoded`() {
        assertTrue(MediaSyncArtSequencer.shouldApplyPatch(uri, currentArtUri = uri, bitmapDecoded = true))
    }

    @Test
    fun `patch is suppressed when the track moved on while the fetch was in flight`() {
        assertFalse(
            "a slow fetch landing after a track advance must never stamp the prior " +
                "track's art onto the current track's metadata",
            MediaSyncArtSequencer.shouldApplyPatch(uri, currentArtUri = otherUri, bitmapDecoded = true),
        )
        assertFalse(MediaSyncArtSequencer.shouldApplyPatch(uri, currentArtUri = null, bitmapDecoded = true))
    }

    @Test
    fun `patch is suppressed when the decode produced no bitmap`() {
        assertFalse(
            "a failed fetch/decode has nothing to patch — the memo's null-decode " +
                "retry law governs the next attempt",
            MediaSyncArtSequencer.shouldApplyPatch(uri, currentArtUri = uri, bitmapDecoded = false),
        )
    }
}
