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

import com.voxmachinaaudio.player.common.foldForIdentity
import com.voxmachinaaudio.player.common.tagValuesAgree
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unaccented Tongue (2026-07-11) — pure-function regression pins for the shared
 * [foldForIdentity] primitive and the two identity-keying sites it feeds:
 * [FilesystemScanPolicy.syntheticAlbumId] (Gate 2, persisted albumId) and [matchesArtist]
 * (Gate 1 comparator). The artist-tab aggregation ([MusicRepository.artists]) is pinned
 * alongside its case-fold sibling in [CasedCohortTest].
 *
 * Pins the campaign's load-bearing claims:
 *  - **ASCII byte-identity** — the ASCII cohort does NOT re-key (no gratuitous reshuffle).
 *  - **Diacritic convergence** — `"Tiësto"` ≡ `"Tiesto"` at both keying sites.
 *  - **Comparator/aggregation parity** — `matchesArtist` folds the SAME way `foldKey` does
 *    (the Juris P0: else the merged artist row's detail view undercounts).
 *  - **Discriminator is NOT diacritic-folded** — it is an exact identifier, not a name.
 *  - **Distinct entities still separate** — the fold merges variants, not everything.
 *
 * Pure JVM — no Room, no Android, no coroutines.
 */
class UnaccentedTongueTest {

    // ── foldForIdentity primitive ─────────────────────────────────────────────

    @Test
    fun `ASCII input is byte-identical to trim + lowercase ROOT (no re-key for ASCII cohort)`() {
        for (s in listOf("Madonna", "  Radiohead ", "GREATEST HITS", "Club Life", "")) {
            assertEquals(
                "foldForIdentity must reduce to trim().lowercase(ROOT) on ASCII input",
                s.trim().lowercase(Locale.ROOT),
                s.foldForIdentity(),
            )
        }
    }

    @Test
    fun `combining diacritics are stripped`() {
        assertEquals("tiesto", "Tiësto".foldForIdentity())
        assertEquals("beyonce", "Beyoncé".foldForIdentity())
        assertEquals("motorhead", "Motörhead".foldForIdentity())
        assertEquals("sigur ros", "Sigur Rós".foldForIdentity())
    }

    @Test
    fun `accented and plain forms fold to the same key`() {
        assertEquals("Tiësto".foldForIdentity(), "Tiesto".foldForIdentity())
        assertEquals("TIËSTO".foldForIdentity(), " tiesto ".foldForIdentity())
    }

    @Test
    fun `non-decomposing letters are left intact (documented lossy-incoherence, no false merge)`() {
        // ø / þ / ß / ł / æ carry no NFD combining-mark decomposition — untouched by design.
        assertEquals("blø", "Blø".foldForIdentity())
        // Contrast: ö DOES decompose (o + combining diaeresis), so Mötley folds to motley…
        assertEquals("motley", "Mötley".foldForIdentity())
        // …but ø does not, so Blø and Blo remain distinct identities (documented incoherence).
        assertNotEquals("Blø".foldForIdentity(), "Blo".foldForIdentity())
    }

    // ── Gate 2: syntheticAlbumId (persisted albumId) ──────────────────────────

    @Test
    fun `syntheticAlbumId converges accented and plain artist onto one albumId`() {
        // The field-report falsifying construction: same album, Tiësto vs Tiesto.
        assertEquals(
            FilesystemScanPolicy.syntheticAlbumId("Club Life", "Tiësto"),
            FilesystemScanPolicy.syntheticAlbumId("Club Life", "Tiesto"),
        )
    }

    @Test
    fun `syntheticAlbumId still separates genuinely different albums`() {
        assertNotEquals(
            FilesystemScanPolicy.syntheticAlbumId("Club Life", "Tiesto"),
            FilesystemScanPolicy.syntheticAlbumId("Drive", "Tiesto"),
        )
    }

    @Test
    fun `syntheticAlbumId null-discriminator overload is byte-identical to the two-arg (I1)`() {
        assertEquals(
            FilesystemScanPolicy.syntheticAlbumId("Club Life", "Tiësto"),
            FilesystemScanPolicy.syntheticAlbumId("Club Life", "Tiësto", null),
        )
    }

    @Test
    fun `discriminator segment is NOT diacritic-folded (exact identifier, not a name)`() {
        // A discriminator differing only by a diacritic must remain DISTINCT — it is an
        // MBID/barcode/catalog identifier, matched exactly, never name-normalized.
        assertNotEquals(
            FilesystemScanPolicy.syntheticAlbumId("A", "B", "Café"),
            FilesystemScanPolicy.syntheticAlbumId("A", "B", "Cafe"),
        )
    }

    // ── Common Measure: tagValuesAgree (review-screen comparison sibling) ──────

    @Test
    fun `tagValuesAgree holds for case-only, edge-space-only and accent-only differences`() {
        assertTrue(tagValuesAgree("the beatles", "The Beatles"))
        assertTrue(tagValuesAgree("  The Beatles ", "The Beatles"))
        assertTrue(tagValuesAgree("Beyonc\u00E9", "Beyonce"))
    }

    @Test
    fun `tagValuesAgree rejects a real difference`() {
        assertFalse(tagValuesAgree("The Beatles", "The Rolling Stones"))
        assertFalse(tagValuesAgree("Don't Stop", "Dont Stop"))
        assertFalse(tagValuesAgree("Don\u2018t", "Don't"))
    }

    @Test
    fun `tagValuesAgree does not fold the curly apostrophe`() {
        assertFalse(tagValuesAgree("Don\u2019t", "Don't"))
        assertFalse(tagValuesAgree("Don't", "Don\u2019t"))
    }

    @Test
    fun `foldForIdentity still leaves the curly apostrophe alone (library keys unchanged)`() {
        assertNotEquals("Don't".foldForIdentity(), "Don\u2019t".foldForIdentity())
        assertEquals("don\u2019t", "Don\u2019t".foldForIdentity())
    }

    // ── Gate 1: matchesArtist comparator (Juris P0 — parity with aggregation) ──

    @Test
    fun `matchesArtist folds diacritics so the merged cohort's detail view does not undercount`() {
        assertTrue(matchesArtist("Tiësto", "Tiesto"))
        assertTrue(matchesArtist("Tiesto", "TIËSTO"))
        assertTrue(matchesArtist(" Beyoncé ", "beyonce"))
    }

    @Test
    fun `matchesArtist still rejects genuinely different artists`() {
        assertFalse(matchesArtist("Tiesto", "Deadmau5"))
    }
}
