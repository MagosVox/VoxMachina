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
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of the Coalesced Enrichment — G1 §5 item 2.
 *
 * Pure-JVM behavioral witness for I-CE-3 + I-CE-4 + I-CE-6 + I-CE-13 on
 * [MediaAnnalist.arbitrateMsSeed]. The function is the lifted pure-merge
 * helper (Honored Witnesses G3 post-audit J-P1) used by
 * [MediaAnnalist.buildFromMediaStoreSeed] when the extractor returns
 * non-null `TrackMetadata`; it is structurally pure (no Android Context,
 * no I/O) and therefore unit-testable directly.
 *
 * Assertions:
 *  - **Five-axis cascade per Charter A1.3** (`?:`-cascade for genre /
 *    composer / compilation / bpm / initialKey). Witnesses I-CE-13.
 *  - **Null-extractor-fallthrough**: when `meta.X` is null, the MS-seeded
 *    `entity.X` survives (A1.3 next-witness-in-priority). Witnesses I-CE-3
 *    + I-CE-13.
 *  - **`lastEnrichedDateModified == entity.dateModified`** unconditional
 *    write. Witnesses I-CE-4 (sentinel short-circuits the Patient Witness
 *    sibling-pass predicate at `SongDao.kt:1707`).
 */
class ArbitrateMsSeedCoalescedEnrichmentTest {

    private fun msSeed(
        genre: String? = null,
        composer: String? = null,
        compilation: Boolean? = null,
        bpm: Int? = null,
        initialKey: String? = null,
        dateModified: Long = 1_700_000_000L,
        lastEnrichedDateModified: Long? = null,
    ): SongEntity = SongEntity(
        id = 42L,
        title = "Seed Title",
        artist = "Seed Artist",
        album = "Seed Album",
        durationMs = 180_000L,
        mimeType = "audio/mpeg",
        bitDepth = null,
        sampleRate = 44_100,
        sourceType = SongEntity.SOURCE_MEDIASTORE,
        uri = "content://media/external/audio/media/42",
        canonicalLocation = "/Music/Seed.mp3",
        fileName = "Seed.mp3",
        dateAdded = 1_699_000_000L,
        dateModified = dateModified,
        lastEnrichedDateModified = lastEnrichedDateModified,
        artResolved = false,
        albumId = 7L,
        albumArtUri = null,
        embeddedArtPath = null,
        genre = genre,
        composer = composer,
        compilation = compilation,
        bpm = bpm,
        initialKey = initialKey,
    )

    private fun meta(
        title: String? = "Extracted Title",
        artist: String? = "Extracted Artist",
        album: String? = "Extracted Album",
        durationMs: Long = 180_000L,
        mimeType: String = "audio/mpeg",
        bitDepth: Int? = null,
        sampleRate: Int? = 44_100,
        year: Int? = null,
        genre: String? = null,
        composer: String? = null,
        compilation: Boolean? = null,
        bpm: Int? = null,
        initialKey: String? = null,
    ): TrackMetadata = TrackMetadata(
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        mimeType = mimeType,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        year = year,
        genre = genre,
        composer = composer,
        compilation = compilation,
        bpm = bpm,
        initialKey = initialKey,
    )

    private val annalist = MediaAnnalist()

    // ─────────────────────────────────────────────────────────────────────────
    // I-CE-3 / I-CE-13 — five-axis cascade per A1.3, extractor-wins arm.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun extractor_supplies_all_five_axes_extractor_values_win() {
        val seed = msSeed() // all five axes null on the MS seed
        val m = meta(
            genre = "Electronic",
            composer = "Thomas Bangalter",
            compilation = false,
            bpm = 128,
            initialKey = "Am",
        )
        val out = annalist.arbitrateMsSeed(seed, m)
        assertEquals("Electronic", out.genre)
        assertEquals("Thomas Bangalter", out.composer)
        assertEquals(false, out.compilation)
        assertEquals(128, out.bpm)
        assertEquals("Am", out.initialKey)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // I-CE-13 (Charter A1.3) — null-extractor-fallthrough: MS-seed wins.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun null_extractor_axes_fall_through_to_ms_seed_per_charter_A1_3() {
        val seed = msSeed(
            genre = "Rock",
            composer = "Seed Composer",
            compilation = true,
            bpm = 100,
            initialKey = "Cm",
        )
        // Extractor returns null for ALL five axes — A1.3 cascade preserves
        // the MS-seeded witnesses as the next-witness-in-priority.
        val m = meta(
            genre = null,
            composer = null,
            compilation = null,
            bpm = null,
            initialKey = null,
        )
        val out = annalist.arbitrateMsSeed(seed, m)
        assertEquals("Rock", out.genre)
        assertEquals("Seed Composer", out.composer)
        assertEquals(true, out.compilation)
        assertEquals(100, out.bpm)
        assertEquals("Cm", out.initialKey)
    }

    @Test
    fun mixed_null_and_present_axes_cascade_independently() {
        val seed = msSeed(genre = "Pop", bpm = 90)
        val m = meta(genre = "Jazz", composer = "Coltrane", bpm = null, initialKey = "F#m")
        val out = annalist.arbitrateMsSeed(seed, m)
        // Extractor present → extractor wins.
        assertEquals("Jazz", out.genre)
        assertEquals("Coltrane", out.composer)
        assertEquals("F#m", out.initialKey)
        // Extractor null → MS-seed survives.
        assertEquals(90, out.bpm)
        // Neither carries compilation.
        assertEquals(null, out.compilation)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // I-CE-4 — lastEnrichedDateModified write.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun lastEnrichedDateModified_set_to_entity_dateModified_per_I_CE_4() {
        val seed = msSeed(dateModified = 1_711_111_111L)
        val m = meta()
        val out = annalist.arbitrateMsSeed(seed, m)
        assertEquals(
            "I-CE-4: arbitrateMsSeed must set lastEnrichedDateModified = entity.dateModified " +
                "so the Patient Witness sibling-pass predicate (SongDao.kt:1003) short-circuits.",
            1_711_111_111L,
            out.lastEnrichedDateModified,
        )
    }

    @Test
    fun lastEnrichedDateModified_unconditional_overrides_existing_seed_value() {
        // Quiet Annalist docid-rotation safety: even when the seed already
        // carries a value (e.g. from a prior sync), the unconditional write
        // ensures the sentinel tracks dateModified directly.
        val seed = msSeed(dateModified = 1_722_222_222L, lastEnrichedDateModified = 1_700_000_000L)
        val m = meta()
        val out = annalist.arbitrateMsSeed(seed, m)
        assertEquals(1_722_222_222L, out.lastEnrichedDateModified)
    }
}
