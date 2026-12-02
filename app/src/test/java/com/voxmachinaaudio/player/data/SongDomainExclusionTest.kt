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

import com.voxmachinaaudio.player.data.db.ChartaProvenance
import com.voxmachinaaudio.player.data.db.SongListRow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D3 trip-wire test for [Song] domain class — Rite of the Wider Witness.
 *
 * The five Wider Witness fields ([genre], [composer], [compilation], [bpm], [initialKey])
 * are persisted on [com.voxmachinaaudio.player.data.db.SongEntity] but deliberately
 * NOT threaded onto the domain [Song] class. The structural exclusion (D3) prevents
 * future Fabricators from accidentally surfacing them on UI / scrobble / external surfaces.
 *
 * **Test pattern:** `toString()`-parse on a `Song(...)` instance. Kotlin data class
 * default `toString()` lists every property as `name=value` — if any of the five
 * forbidden field names ever appear in the output, this test fails. Mirrors the
 * `DiagnosticsTextExporterTest.kt:1817` precedent pattern.
 *
 * Forward-watch: if a future rite ever needs to surface one of these fields on a UI
 * surface, the doctrinal amendment MUST be filed first and this test updated to
 * carve out the specific field — not silently weakened.
 *
 * **Carve-out recorded (Rite of the Witnessed Pressing, WP-I9):** [composer] now
 * surfaces via the Charta-scoped [com.voxmachinaaudio.player.data.db.ChartaProvenance]
 * carrier ONLY — a dedicated per-track projection read by
 * [com.voxmachinaaudio.player.data.db.SongDao.chartaProvenance], never a [Song] field.
 * This exclusion governs [Song] / `ScrobbleMetadata` specifically, not all UI: the test
 * below remains correct and unweakened because composer still never appears on `Song`.
 *
 * **Second carve-out (Rite of the Marked Pressing, MP-I3):** `recordLabel` is
 * DISPLAY-ONLY per the same discipline — it surfaces via [ChartaProvenance] ONLY and
 * MUST NEVER enter [Song]. Folded into the same D3 trip-wire below (`recordLabel=`
 * added to the forbidden-token list) so a future accidental `Song.recordLabel` field
 * fails this test exactly like the five original Wider Witness fields would.
 * `albumBarcode` is NOT added to this list — unlike `recordLabel`, it legitimately
 * feeds the identity cascade (`LibrarySyncManager.resolveTrackDiscriminator`) via the
 * separate [com.voxmachinaaudio.player.data.db.SongDao.IdentityRecomputeCandidate]
 * projection, so its absence from [Song] is not itself the invariant under test here.
 */
class SongDomainExclusionTest {

    @Test
    fun song_toString_does_not_carry_any_of_the_five_wider_witness_fields() {
        val song = Song(
            id = 1L,
            title = "Title",
            artist = "Artist",
            album = "Album",
            albumId = 1L,
            durationMs = 1L,
            uri = "u",
            albumArtUri = null,
            folderPath = "p",
            dateAdded = 1L,
        )
        val rendered = song.toString()
        // Each forbidden field name must not appear as a property in the data class
        // toString — the canonical Kotlin form is `name=value`. We check for `name=`
        // to avoid false-positives on substring matches inside other property values.
        val forbidden = listOf("genre=", "composer=", "compilation=", "bpm=", "initialKey=", "recordLabel=")
        for (token in forbidden) {
            assertFalse(
                "D3 violation: Song.toString() carries forbidden Wider Witness field '$token' — " +
                    "see Rite of the Wider Witness D3 / SongEntity.toSong() KDoc",
                rendered.contains(token),
            )
        }
    }

    /**
     * WP-I1 guard (Rite of the Witnessed Pressing, Gate 1) — [ChartaProvenance] is the ONLY
     * new carrier the rite introduces for the four pressing-provenance fields
     * ([SongListRow]'s narrow Lean Window projection — the library/playback/UI-list read
     * path — still lacks them, and [Song] (asserted above) still lacks composer). This is
     * the reflection-based sibling to the grep-guard the campaign doc calls for: it proves
     * the exposure seam did not widen beyond the Charta-scoped carrier by construction.
     *
     * `toString()`-parse pattern, same idiom as the test above — checked against
     * [SongListRow] rather than [Song] because [SongListRow] is the Lean Window's own
     * narrow projection (the sibling wall [ChartaProvenance] sits beside).
     */
    @Test
    fun songListRow_toString_does_not_carry_any_of_the_four_pressing_provenance_fields() {
        val row = SongListRow(
            id = 1L,
            title = "Title",
            artist = "Artist",
            album = "Album",
            albumId = 1L,
            durationMs = 1L,
            uri = "u",
            albumArtUri = null,
            embeddedArtPath = null,
            canonicalLocation = "loc",
            dateAdded = 1L,
            bitDepth = null,
            sampleRate = null,
            dateModified = 0L,
            mimeType = null,
            trackNumber = null,
            discNumber = null,
            albumArtist = null,
            lastEnrichedDateModified = null,
            mbid = null,
            fileName = "f",
            fileSize = null,
            releaseYear = null,
            compressionType = null,
            containerFormat = null,
        )
        val rendered = row.toString()
        // albumMedia= / albumCatalogNumber= are unambiguous; "albumVersion=" and "composer="
        // share the "genre="-style false-positive risk only with each other's own name, so
        // the plain `name=` check is safe (no other SongListRow field shares these prefixes).
        val forbidden = listOf("albumMedia=", "albumVersion=", "albumCatalogNumber=", "composer=")
        for (token in forbidden) {
            assertFalse(
                "WP-I1 violation: SongListRow.toString() carries forbidden pressing-provenance " +
                    "field '$token' — the Lean Window's library/playback/UI-list projection must " +
                    "never carry the Charta-scoped fields; see ChartaProvenance / SongDao.chartaProvenance",
                rendered.contains(token),
            )
        }
    }

    /**
     * Companion positive-control: proves [ChartaProvenance] itself DOES carry all six
     * fields (so the negative checks above are meaningful — they are not merely absent
     * because the fields don't exist anywhere).
     */
    @Test
    fun chartaProvenance_toString_carries_all_pressing_provenance_fields() {
        val provenance = ChartaProvenance(
            id = 1L,
            albumMedia = "CD",
            albumVersion = "Deluxe",
            albumCatalogNumber = "CAT-1",
            composer = "J.S. Bach",
            recordLabel = "Deutsche Grammophon",
            albumBarcode = "0028947793281",
        )
        val rendered = provenance.toString()
        val expected = listOf(
            "albumMedia=", "albumVersion=", "albumCatalogNumber=", "composer=",
            "recordLabel=", "albumBarcode=",
        )
        for (token in expected) {
            assertTrue(
                "Positive control: ChartaProvenance must be the carrier that DOES carry '$token' " +
                    "— otherwise the negative guards above would be vacuous",
                rendered.contains(token),
            )
        }
    }
}
