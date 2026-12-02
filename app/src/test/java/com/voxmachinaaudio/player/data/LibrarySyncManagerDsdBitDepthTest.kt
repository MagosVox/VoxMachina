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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for Gate 4 (I19) — Bit-Depth ghost closure on the MediaStore-seeded path.
 *
 * ## TA1
 * [derivedBitDepth] returns `null` for any cursor row whose `MIME_TYPE` is in
 * [com.voxmachinaaudio.player.data.db.SongEntity.DSD_MIME_TYPES], regardless of what
 * value the MediaStore `bits_per_sample` column reports (1, 8, or any other DSF bps
 * semantic). Non-DSD rows preserve the raw value (PCM regression guard).
 *
 * ## TA2
 * The "1-bit" / "DSD - 1" Bit-Depth chip never appears in the Discerning Sieve. DSF tracks
 * carry `bitDepth = null` per the honor-or-refuse posture.
 *
 * ## TA3
 * The fix at `LibrarySyncManager.kt:6024` routes the MediaStore-seeded bitDepth value
 * through [derivedBitDepth] at cursor-to-SongEntity construction.
 *
 * Per Regent Option-1 ruling (2026-05-10): exercise [derivedBitDepth] directly,
 * bypassing cursor-row construction entirely. Forgiving Query precedent
 * (`LibrarySyncManagerForgivingQueryTest.kt:77-103`) demonstrates that pure-JVM
 * Cursor stubs cannot drive `queryMediaStoreSongs` end-to-end without Robolectric
 * because `MediaStore.Audio.Media.EXTERNAL_CONTENT_URI` is a static stub returning
 * `null` and `ContentUris.withAppendedId(null, id).toString()` NPEs before any
 * bitDepth assertion runs.
 *
 * Rite of the Triune Witness — Gate 4 (I19).
 */
class LibrarySyncManagerDsdBitDepthTest {

    // =========================================================================
    // DSD MIME branch — must coerce to null regardless of raw bps
    // =========================================================================

    @Test
    fun `audio dsf with bps 1 returns null`() {
        assertNull(
            "DSD MIME 'audio/dsf' must coerce bitDepth to null per I19",
            derivedBitDepth("audio/dsf", 1),
        )
    }

    @Test
    fun `audio x-dsf with bps 1 returns null`() {
        assertNull(
            "DSD MIME 'audio/x-dsf' must coerce bitDepth to null per I19",
            derivedBitDepth("audio/x-dsf", 1),
        )
    }

    @Test
    fun `audio dsd with bps 8 returns null`() {
        assertNull(
            "DSD MIME 'audio/dsd' must coerce bitDepth to null per I19 (bps=8 MSB-first)",
            derivedBitDepth("audio/dsd", 8),
        )
    }

    @Test
    fun `dsd MIME match is case insensitive`() {
        assertNull(
            "DSD MIME match must be case-insensitive — 'AUDIO/DSF' must still coerce to null",
            derivedBitDepth("AUDIO/DSF", 1),
        )
    }

    // =========================================================================
    // Non-DSD branch — raw value preserved
    // =========================================================================

    @Test
    fun `null mime type preserves raw value`() {
        assertEquals(
            "null MIME is not DSD — non-DSD path must preserve raw value",
            1,
            derivedBitDepth(null, 1),
        )
    }

    @Test
    fun `audio flac with bps 24 preserves 24 regression guard`() {
        assertEquals(
            "PCM regression guard — non-DSD MIME must preserve raw bitDepth",
            24,
            derivedBitDepth("audio/flac", 24),
        )
    }

    @Test
    fun `audio flac with null bps preserves null`() {
        assertNull(
            "PCM null preserved — non-DSD MIME with null raw must remain null",
            derivedBitDepth("audio/flac", null),
        )
    }
}
