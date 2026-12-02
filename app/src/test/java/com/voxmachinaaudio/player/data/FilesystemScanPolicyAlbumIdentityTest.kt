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
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Path-level proof artifact for the album-identity hardening at
 * [MediaAnnalist.kt:1016] and [LibrarySyncManager.kt:4482].
 *
 * The `syntheticAlbumId` callsites cascade `albumArtist?.takeUnless { it.isBlank() } ?: artist`
 * before keying. These tests exercise the cascade's three operative cases:
 *
 *   1. albumArtist witnessed and shared across tracks with varying per-track artist
 *      (CUE-enriched DSD with per-track PERFORMER, classical compilations, guest credits)
 *      → all tracks collapse onto one album identity. This is the targeted fix; the
 *      pre-fix keying split such albums across the Cantor's albumId-equality grouping.
 *   2. albumArtist absent (null or blank) with varying per-track artist → cascade falls
 *      back to per-track artist; tracks get distinct identities. Preserves pre-fix
 *      behavior for the cohort the fix was not designed to address.
 *   3. albumArtist absent with consistent per-track artist (single-artist album, dominant
 *      cohort) → cascade falls back to per-track artist; identical to pre-fix. Backward-
 *      compatible by construction.
 *
 * The cascade itself is reproduced inline below to keep the test pure-JVM and free of
 * any Android `Context` dependency. The production cascade lives at the two callsites
 * cited above; both apply identical logic.
 */
class FilesystemScanPolicyAlbumIdentityTest {

    private fun albumIdFor(album: String, artist: String, albumArtist: String?): Long =
        FilesystemScanPolicy.syntheticAlbumId(
            album,
            albumArtist?.takeUnless { it.isBlank() } ?: artist,
        )

    @Test
    fun varyingPerTrackArtistWithSharedAlbumArtist_collapsesToOneAlbumId() {
        // CUE-enriched DSD: every track has its own PERFORMER, but the album-level
        // PERFORMER is shared. The fix keys on albumArtist; all four collapse to one.
        val album = "Live in Concert"
        val albumArtist = "London Symphony Orchestra"
        val ids = listOf(
            albumIdFor(album, artist = "Soloist A", albumArtist = albumArtist),
            albumIdFor(album, artist = "Soloist B", albumArtist = albumArtist),
            albumIdFor(album, artist = "Soloist C with Guest", albumArtist = albumArtist),
            albumIdFor(album, artist = "London Symphony Orchestra", albumArtist = albumArtist),
        ).toSet()

        assertEquals(
            "Tracks sharing albumArtist must collapse to one albumId regardless of " +
                "per-track artist variation. Got: $ids",
            1,
            ids.size,
        )
    }

    @Test
    fun variousArtistsCompilation_collapsesToOneAlbumId() {
        // Compilation with `albumArtist = "Various Artists"` and per-track artist drawn
        // from each contributing band. The Cantor must show all 12 tracks as one album.
        val album = "Now That's What I Call Music! 90"
        val albumArtist = "Various Artists"
        val perTrackArtists = listOf(
            "Artist A", "Artist B", "Artist C", "Artist D",
            "Artist E", "Artist F", "Artist G", "Artist H",
            "Artist I", "Artist J", "Artist K", "Artist L",
        )

        val ids = perTrackArtists
            .map { albumIdFor(album, artist = it, albumArtist = albumArtist) }
            .toSet()

        assertEquals(
            "Various-Artists compilation must collapse to one albumId. Got: $ids",
            1,
            ids.size,
        )
    }

    @Test
    fun absentAlbumArtist_fallsBackToPerTrackArtist() {
        // No albumArtist witnessed (null OR blank). Cascade falls back to per-track
        // artist; tracks with distinct artists get distinct ids — preserves pre-fix
        // behavior for the cohort the fix was not designed to address.
        val album = "Untitled"

        val nullAA_ArtistA = albumIdFor(album, artist = "Artist A", albumArtist = null)
        val nullAA_ArtistB = albumIdFor(album, artist = "Artist B", albumArtist = null)
        val blankAA_ArtistA = albumIdFor(album, artist = "Artist A", albumArtist = "")
        val whitespaceAA_ArtistA = albumIdFor(album, artist = "Artist A", albumArtist = "   ")

        assertNotEquals(
            "Distinct per-track artists with no albumArtist must produce distinct ids.",
            nullAA_ArtistA,
            nullAA_ArtistB,
        )
        assertEquals(
            "Blank albumArtist must be treated as absent (cascade falls to artist).",
            nullAA_ArtistA,
            blankAA_ArtistA,
        )
        assertEquals(
            "Whitespace-only albumArtist must be treated as absent (isBlank covers).",
            nullAA_ArtistA,
            whitespaceAA_ArtistA,
        )
    }

    @Test
    fun singleArtistAlbum_dominantCohort_isBackwardCompatible() {
        // Single-artist album where albumArtist == artist (or is absent). Pre-fix and
        // post-fix produce identical synthetic ids. The dominant cohort is unaffected.
        val album = "Kind of Blue"
        val artist = "Miles Davis"

        val withMatchingAlbumArtist = albumIdFor(album, artist = artist, albumArtist = artist)
        val withNullAlbumArtist = albumIdFor(album, artist = artist, albumArtist = null)
        val preFixEquivalent = FilesystemScanPolicy.syntheticAlbumId(album, artist)

        assertEquals(
            "albumArtist == artist must produce the same id as artist alone.",
            preFixEquivalent,
            withMatchingAlbumArtist,
        )
        assertEquals(
            "albumArtist == null with artist X must produce the same id as artist X alone.",
            preFixEquivalent,
            withNullAlbumArtist,
        )
    }

    @Test
    fun distinctAlbums_sameAlbumArtist_doNotCollide() {
        // Two compilations both keyed on "Various Artists" but with different album
        // names must produce distinct ids. The collapse only applies within an album,
        // never across albums.
        val albumArtist = "Various Artists"
        val id1 = albumIdFor("Now 90", artist = "Anyone", albumArtist = albumArtist)
        val id2 = albumIdFor("Now 91", artist = "Anyone", albumArtist = albumArtist)

        assertNotEquals(
            "Distinct albums sharing the same albumArtist must remain distinct.",
            id1,
            id2,
        )
    }

    @Test
    fun syntheticAlbumIds_areAlwaysNegative_neverCollideWithMediaStoreSpace() {
        // syntheticAlbumId forces the FNV-1a output negative via h.inv() on non-negative;
        // MediaStore assigns positive album IDs. The negative space never conflicts.
        // Sample across a representative input set including the cascade variants.
        val samples = listOf(
            albumIdFor("A", "X", "Y"),
            albumIdFor("A", "X", null),
            albumIdFor("Compilation", "Soloist", "Various Artists"),
            albumIdFor("Untitled", "Unknown", ""),
            albumIdFor("<unknown>", "<unknown>", null),
        )
        samples.forEach { id ->
            assert(id < 0L) { "syntheticAlbumId must be negative; got $id" }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Sundered Pressing — Gate 2. The 3-arg syntheticAlbumId overload:
    // I1 byte-identity (empty-discriminator collapse), U+001F-separated third
    // segment when present, and no-collision-with-2-arg guarantees.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `SP_I1_null_discriminator_produces_byte_identical_hash_to_2_arg_overload`() {
        // The load-bearing I1 regression guard: an untagged corpus (no discriminator
        // ever resolved) MUST produce the identical Long, not merely an equivalent one.
        val twoArg = FilesystemScanPolicy.syntheticAlbumId("Bocanada", "Gustavo Cerati")
        val threeArgNull = FilesystemScanPolicy.syntheticAlbumId("Bocanada", "Gustavo Cerati", null)
        assertEquals(
            "3-arg overload with null discriminator must be byte-identical to the 2-arg " +
                "overload's hash — this is the entire I1 contract.",
            twoArg,
            threeArgNull,
        )
    }

    @Test
    fun `SP_I1_blank_discriminator_also_collapses_to_2_arg_hash`() {
        // Blank (empty string / whitespace-only) must be treated as absent, same as the
        // existing albumArtist blank-guard convention elsewhere in this file.
        val twoArg = FilesystemScanPolicy.syntheticAlbumId("Bocanada", "Gustavo Cerati")
        val threeArgEmpty = FilesystemScanPolicy.syntheticAlbumId("Bocanada", "Gustavo Cerati", "")
        val threeArgWhitespace = FilesystemScanPolicy.syntheticAlbumId("Bocanada", "Gustavo Cerati", "   ")
        assertEquals(twoArg, threeArgEmpty)
        assertEquals(twoArg, threeArgWhitespace)
    }

    @Test
    fun `SP_I1_untagged_corpus_partition_is_byte_identical_across_many_albums`() {
        // Broader I1 proof: an untagged corpus of several distinct (album, artist) pairs
        // must produce a partition (grouping) AND per-album hash identical to the 2-arg
        // baseline — not just a single-pair spot check.
        val corpus = listOf(
            "Bocanada" to "Gustavo Cerati",
            "Kind of Blue" to "Miles Davis",
            "Now 90" to "Various Artists",
            "<unknown>" to "<unknown>",
        )
        corpus.forEach { (album, artist) ->
            assertEquals(
                "Untagged pair ($album, $artist) must hash identically pre/post Gate 2",
                FilesystemScanPolicy.syntheticAlbumId(album, artist),
                FilesystemScanPolicy.syntheticAlbumId(album, artist, null),
            )
        }
    }

    @Test
    fun `SP_present_discriminator_produces_different_hash_than_absent`() {
        // A present, non-blank discriminator MUST change the hash — otherwise the third
        // segment is silently inert and no edition split could ever occur.
        val withoutDiscriminator = FilesystemScanPolicy.syntheticAlbumId("Bocanada", "Gustavo Cerati", null)
        val withDiscriminator = FilesystemScanPolicy.syntheticAlbumId("Bocanada", "Gustavo Cerati", "Deluxe Edition")
        assertNotEquals(withoutDiscriminator, withDiscriminator)
    }

    @Test
    fun `SP_distinct_discriminators_produce_distinct_hashes_truthful_split`() {
        // Two different discriminator values for the same (album, artist) pair must
        // produce two different albumIds — the mechanism I3's truthful-split relies on.
        val vinyl = FilesystemScanPolicy.syntheticAlbumId("Bocanada", "Gustavo Cerati", "Vinyl")
        val cd = FilesystemScanPolicy.syntheticAlbumId("Bocanada", "Gustavo Cerati", "CD")
        assertNotEquals(vinyl, cd)
    }

    @Test
    fun `SP_discriminator_is_trimmed_and_lowercased_before_hashing`() {
        // Consistent with the album/artist normalization already applied — case and
        // whitespace variance in the discriminator string must not fracture identity.
        val a = FilesystemScanPolicy.syntheticAlbumId("Bocanada", "Gustavo Cerati", "Deluxe Edition")
        val b = FilesystemScanPolicy.syntheticAlbumId("Bocanada", "Gustavo Cerati", "  DELUXE edition  ")
        assertEquals(a, b)
    }

    @Test
    fun `SP_discriminator_present_hash_is_negative`() {
        val id = FilesystemScanPolicy.syntheticAlbumId("Bocanada", "Gustavo Cerati", "Vinyl")
        assert(id < 0L) { "3-arg overload output must stay in the negative synthetic space; got $id" }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Single Tongue — G1/U1: NUL-corrupted twin collapses to the SAME
    // synthetic albumId as its clean counterpart. Before U1, a NUL-joined multi-value
    // tag string (e.g. an ID3v2.4 TALB "\0"-multi-string, or a non-conformant APE/Vorbis
    // writer) reached this hash UNNORMALIZED and produced a DIFFERENT albumId than the
    // same album's clean tag — splitting one logical album into two Cantor cards. Per
    // decoder-site KDoc above (`Inputs are trimmed and lowercased... ID3v2 decoding
    // strips all control bytes`), every decoder now runs `normalizeTagText`
    // (splitFirstNonBlank + control-byte strip) BEFORE the string ever reaches
    // syntheticAlbumId — proven here by applying that same primitive to the raw
    // (pre-normalization) tag text and asserting the hash collapses to one value.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `G1-U1 NUL-corrupted album twin collapses to the SAME albumId as its clean counterpart`() {
        val cleanAlbum = "Greatest Hits"
        // Simulates a pre-normalization NUL-joined multi-value string a non-conformant
        // tagger might emit (ID3v2.4 multi-string convention, or a stray NUL byte).
        val corruptedAlbum = "Greatest Hits Greatest Hits (Remastered)"
        val artist = "Queen"

        val cleanId = FilesystemScanPolicy.syntheticAlbumId(
            com.voxmachinaaudio.player.common.normalizeTagText(cleanAlbum) ?: cleanAlbum,
            artist,
        )
        val corruptedId = FilesystemScanPolicy.syntheticAlbumId(
            com.voxmachinaaudio.player.common.normalizeTagText(corruptedAlbum) ?: corruptedAlbum,
            artist,
        )

        assertEquals(
            "A NUL-corrupted album tag must normalize to the same first-segment string as " +
                "its clean counterpart, producing ONE albumId, not two.",
            cleanId,
            corruptedId,
        )
    }

    @Test
    fun `G1-U1 without normalization the NUL-corrupted twin WOULD have produced a different albumId`() {
        // Negative control proving the fix is load-bearing: feeding the raw
        // (un-normalized) corrupted string directly into syntheticAlbumId — the
        // pre-U1 behavior — produces a DIFFERENT id than the clean tag.
        val cleanId = FilesystemScanPolicy.syntheticAlbumId("Greatest Hits", "Queen")
        val rawCorruptedId = FilesystemScanPolicy.syntheticAlbumId(
            "Greatest Hits Greatest Hits (Remastered)",
            "Queen",
        )
        assertNotEquals(
            "Un-normalized NUL-joined text must NOT already collapse to the clean id — " +
                "otherwise this test would not be proving the normalizer is load-bearing.",
            cleanId,
            rawCorruptedId,
        )
    }
}
