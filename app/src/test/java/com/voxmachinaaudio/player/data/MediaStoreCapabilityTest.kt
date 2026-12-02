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

import com.voxmachinaaudio.player.data.db.SongEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Truth-table unit tests for [MediaStoreCapability.isCapable].
 *
 * All [android.os.Build.VERSION.SDK_INT] reads are bypassed by injecting
 * [apiLevel] explicitly through the overload parameter — no Robolectric needed.
 *
 * **Coverage:**
 *  - API 31+ branch: full predicate (durationMs > 0 && sampleRate != null && sampleRate > 0
 *    && !mimeType.isNullOrBlank()) — one test per clause boundary.
 *  - API 29-30 branch: reduced predicate (durationMs > 0 && !mimeType.isNullOrBlank()) —
 *    one test per clause boundary.
 *  - Cross-branch: a row that satisfies only the reduced predicate is incapable on API 31+.
 *
 * Rite of the Gilded Census — Gate 1.
 *
 * Resurrection note (granted-tree-resurrection): SongEntity constructor updated for
 * Granted Tree Gate 2 schema — `folderPath` replaced by `canonicalLocation`; all other
 * fields and the MediaStoreCapability.isCapable API are unchanged.
 */
class MediaStoreCapabilityTest {

    // -------------------------------------------------------------------------
    // Minimal SongEntity seed — only fields inspected by isCapable matter.
    // All Room-mandatory fields are filled with inert defaults.
    // -------------------------------------------------------------------------

    private fun seed(
        durationMs: Long = 180_000L,
        sampleRate: Int? = 44_100,
        mimeType: String? = "audio/flac",
    ): SongEntity = SongEntity(
        id = 1L,
        title = "T",
        artist = "A",
        album = "B",
        albumId = 0L,
        durationMs = durationMs,
        uri = "content://media/1",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/storage/emulated/0/Music",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = sampleRate,
        mimeType = mimeType,
    )

    // =========================================================================
    // API 31+ branch (full predicate)
    // =========================================================================

    /**
     * TA1: All four clauses satisfied on API 31 — isCapable returns true.
     * TA2: A fully-described MediaStore row on API 31+ passes through the Arbiter without
     *      Annalist I/O, honouring Gate Invariant I3.
     * TA3: Full predicate satisfied → capable row classification is correct.
     *      Cites [Doctrine/charter.md §I.1]: build for truth, not convenience.
     */
    @Test
    fun `API31 all clauses satisfied returns true`() {
        assertTrue(MediaStoreCapability.isCapable(seed(), apiLevel = 31))
    }

    /**
     * TA1: durationMs = 0 on API 31 — isCapable returns false.
     * TA2: A zero-duration row (e.g. DSD file MediaStore cannot parse) is routed to the
     *      Annalist, preventing silent data loss of playback duration.
     * TA3: durationMs > 0 clause fails → incapable regardless of other fields.
     */
    @Test
    fun `API31 zero duration returns false`() {
        assertFalse(MediaStoreCapability.isCapable(seed(durationMs = 0L), apiLevel = 31))
    }

    /**
     * TA1: durationMs < 0 on API 31 — isCapable returns false.
     * TA2: Negative duration (MediaStore sometimes returns -1 for unreadable containers)
     *      is correctly classified as incapable.
     * TA3: durationMs > 0 clause fails for negative values.
     */
    @Test
    fun `API31 negative duration returns false`() {
        assertFalse(MediaStoreCapability.isCapable(seed(durationMs = -1L), apiLevel = 31))
    }

    /**
     * TA1: sampleRate = null on API 31 — isCapable returns false.
     * TA2: A row where MediaStore omitted the sample rate (absent on API 29-30, or
     *      the container is opaque) is routed to the Annalist for enrichment.
     * TA3: sampleRate != null clause fails when sampleRate is null.
     */
    @Test
    fun `API31 null sampleRate returns false`() {
        assertFalse(MediaStoreCapability.isCapable(seed(sampleRate = null), apiLevel = 31))
    }

    /**
     * TA1: sampleRate = 0 on API 31 — isCapable returns false.
     * TA2: MediaStore may return 0 for sampleRate on containers it cannot fully parse;
     *      a zero sample rate is not meaningful for decoder selection and must trigger Annalist.
     * TA3: sampleRate!! > 0 clause fails when sampleRate is zero.
     */
    @Test
    fun `API31 zero sampleRate returns false`() {
        assertFalse(MediaStoreCapability.isCapable(seed(sampleRate = 0), apiLevel = 31))
    }

    /**
     * TA1: mimeType = null on API 31 — isCapable returns false.
     * TA2: A row with null mimeType cannot be routed to the correct decoder; Annalist
     *      extraction is required to determine the format.
     * TA3: !mimeType.isNullOrBlank() clause fails when mimeType is null.
     */
    @Test
    fun `API31 null mimeType returns false`() {
        assertFalse(MediaStoreCapability.isCapable(seed(mimeType = null), apiLevel = 31))
    }

    /**
     * TA1: mimeType = blank string on API 31 — isCapable returns false.
     * TA2: A row with blank mimeType (MediaStore emitted whitespace) cannot be used for
     *      decoder selection; the Annalist must supply a concrete mimeType.
     * TA3: !mimeType.isNullOrBlank() clause fails when mimeType is blank.
     */
    @Test
    fun `API31 blank mimeType returns false`() {
        assertFalse(MediaStoreCapability.isCapable(seed(mimeType = "   "), apiLevel = 31))
    }

    // =========================================================================
    // API 29-30 branch (reduced predicate — sampleRate not required)
    // =========================================================================

    /**
     * TA1: durationMs > 0 && mimeType non-blank on API 29 — isCapable returns true.
     * TA2: On pre-S devices where MediaStore does not expose sampleRate, a row with
     *      duration and mimeType is correctly classified as capable without requiring
     *      Annalist I/O.
     * TA3: Reduced predicate satisfied → capable classification on API 29.
     */
    @Test
    fun `API29 duration positive and mimeType non-blank returns true`() {
        assertTrue(MediaStoreCapability.isCapable(seed(sampleRate = null), apiLevel = 29))
    }

    /**
     * TA1: durationMs > 0 && mimeType non-blank on API 30 — isCapable returns true.
     * TA2: API 30 boundary is within the reduced-predicate branch.
     * TA3: Reduced predicate satisfied → capable classification on API 30.
     */
    @Test
    fun `API30 duration positive and mimeType non-blank returns true`() {
        assertTrue(MediaStoreCapability.isCapable(seed(sampleRate = null), apiLevel = 30))
    }

    /**
     * TA1: durationMs = 0 on API 29 — isCapable returns false.
     * TA2: Zero duration is incapable on both API branches; the row needs Annalist enrichment.
     * TA3: durationMs > 0 clause fails on API 29 reduced predicate.
     */
    @Test
    fun `API29 zero duration returns false`() {
        assertFalse(MediaStoreCapability.isCapable(seed(durationMs = 0L, sampleRate = null), apiLevel = 29))
    }

    /**
     * TA1: mimeType = null on API 29 — isCapable returns false.
     * TA2: Null mimeType is incapable on both API branches.
     * TA3: !mimeType.isNullOrBlank() clause fails on API 29 reduced predicate.
     */
    @Test
    fun `API29 null mimeType returns false`() {
        assertFalse(MediaStoreCapability.isCapable(seed(mimeType = null, sampleRate = null), apiLevel = 29))
    }

    // =========================================================================
    // Cross-branch boundary
    // =========================================================================

    /**
     * TA1: A row satisfying only the reduced predicate (duration + mimeType, null sampleRate)
     *      returns true on API 30 and false on API 31.
     * TA2: A device that upgraded from API 30 to API 31 will route the same row through the
     *      Annalist on API 31+ (requiring enrichment), rather than treating it as capable.
     *      This prevents sample-rate-absent rows from silently bypassing Annalist on S+.
     * TA3: The API 31 boundary strictly tightens the predicate; a row marginal on API 29-30
     *      is incapable on API 31+.
     */
    @Test
    fun `reduced-predicate row is capable on API30 but incapable on API31`() {
        val marginal = seed(sampleRate = null) // passes reduced, fails full
        assertTrue("must be capable on API 30", MediaStoreCapability.isCapable(marginal, apiLevel = 30))
        assertFalse("must be incapable on API 31", MediaStoreCapability.isCapable(marginal, apiLevel = 31))
    }
}
