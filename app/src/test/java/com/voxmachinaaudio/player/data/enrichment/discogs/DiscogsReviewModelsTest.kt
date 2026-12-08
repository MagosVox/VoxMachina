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

package com.voxmachinaaudio.player.data.enrichment.discogs

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [discogsBuildFieldComparisons] / [discogsGenreTagValue] / [splitDiscogsTitle] —
 * Rite of the Concordant Ledger, Gate 2 ("Apply, revert, and UI"), Regent
 * Ruling 1 ("write ALL the distinctive Discogs fields"). `memory/proposed/
 * campaign_rite_of_the_concordant_ledger.md` §6 G2, §3 CL-INV-2.
 */
class DiscogsReviewModelsTest {

    private fun song(
        title: String = "Title",
        artist: String = "Artist",
        album: String = "",
        albumArtist: String? = null,
        releaseYear: Int? = null,
        recordLabel: String? = null,
        albumCatalogNumber: String? = null,
        genre: String? = null,
        trackNumber: Int? = null,
        discNumber: Int? = null,
        albumBarcode: String? = null,
        albumMedia: String? = null,
        composer: String? = null,
        releaseDate: String? = null,
        style: String? = null,
        country: String? = null,
        producer: String? = null,
        engineer: String? = null,
        mixer: String? = null,
    ) = SongEntity(
        id = 1L,
        title = title,
        artist = artist,
        album = album,
        albumArtist = albumArtist,
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://stub/1",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/storage/x/1",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        dateModified = 0L,
        mimeType = "audio/flac",
        fileSize = 40_000_000L,
        compressionType = null,
        trackNumber = trackNumber,
        discNumber = discNumber,
        releaseYear = releaseYear,
        recordLabel = recordLabel,
        albumCatalogNumber = albumCatalogNumber,
        genre = genre,
        albumBarcode = albumBarcode,
        albumMedia = albumMedia,
        composer = composer,
        releaseDate = releaseDate,
        style = style,
        country = country,
        producer = producer,
        engineer = engineer,
        mixer = mixer,
    )

    private fun candidate(
        title: String? = "Boards Of Canada - Geogaddi",
        year: String? = "2002",
        genres: String = "Electronic",
        styles: String = "IDM",
        labels: String = "Warp Records",
        catalogNumber: String? = "WARPCD177",
        matchedTrackTitle: String? = null,
        matchedTrackArtist: String? = null,
        matchedTrackNumber: Int? = null,
        matchedTrackDiscNumber: Int? = null,
        matchedTrackIsConfident: Boolean = false,
        releaseDate: String? = null,
        barcode: String? = null,
        media: String? = null,
        composer: String? = null,
        producer: String? = null,
        engineer: String? = null,
        mixer: String? = null,
        country: String? = "UK",
    ) = DiscogsCandidateEntity(
        songId = 1L,
        discogsReleaseId = 123L,
        title = title,
        year = year,
        genres = genres,
        styles = styles,
        labels = labels,
        catalogNumber = catalogNumber,
        country = country,
        relevance = 0.9,
        isExactMatch = true,
        resolved = true,
        rank = 0,
        matchedTrackTitle = matchedTrackTitle,
        matchedTrackArtist = matchedTrackArtist,
        matchedTrackNumber = matchedTrackNumber,
        matchedTrackDiscNumber = matchedTrackDiscNumber,
        matchedTrackConfidence = if (matchedTrackIsConfident) 1.0 else null,
        matchedTrackIsConfident = matchedTrackIsConfident,
        releaseDate = releaseDate,
        barcode = barcode,
        media = media,
        composer = composer,
        producer = producer,
        engineer = engineer,
        mixer = mixer,
    )

    // =========================================================================
    // splitDiscogsTitle
    // =========================================================================

    @Test
    fun `splitDiscogsTitle splits on the first literal dash-separator`() {
        val (artist, album) = splitDiscogsTitle("Boards Of Canada - Geogaddi")
        assertEquals("Boards Of Canada", artist)
        assertEquals("Geogaddi", album)
    }

    @Test
    fun `splitDiscogsTitle with no separator returns both null`() {
        val (artist, album) = splitDiscogsTitle("Untitled")
        assertNull(artist)
        assertNull(album)
    }

    @Test
    fun `splitDiscogsTitle with null or blank input returns both null`() {
        assertEquals(null to null, splitDiscogsTitle(null))
        assertEquals(null to null, splitDiscogsTitle("   "))
    }

    // =========================================================================
    // discogsGenreTagValue — the genre[] comma-join tag-mapping decision.
    // =========================================================================

    @Test
    fun `discogsGenreTagValue joins multiple genres with comma-space`() {
        assertEquals("Electronic, Ambient", discogsGenreTagValue("Electronic,Ambient"))
    }

    @Test
    fun `discogsGenreTagValue trims whitespace around each entry`() {
        assertEquals("Electronic, Ambient", discogsGenreTagValue(" Electronic , Ambient "))
    }

    @Test
    fun `discogsGenreTagValue returns null for blank or empty input`() {
        assertNull(discogsGenreTagValue(""))
        assertNull(discogsGenreTagValue("   "))
        assertNull(discogsGenreTagValue(",,,"))
    }

    // =========================================================================
    // discogsBuildFieldComparisons — the six-field comparison set (Regent
    // Ruling 1 widened this from three to six), now fifteen/nineteen after
    // Rite of the Full Concordance, Gate 3 appended nine blind-write fields.
    // =========================================================================

    // Campaign A (Rite of the Answered Witness) closed §16 "Bundle the Readback"
    // in both tiers: Tier α (BARCODE/MEDIA/COMPOSER) then Tier β (RELEASE_DATE/
    // STYLE/COUNTRY/PRODUCER/ENGINEER/MIXER) — every former Full Concordance
    // blind-write field now reads back a real SongEntity column, so the
    // `fullConcordanceBlindFields` test set this file used to carry (six members,
    // pre-A-G3) is removed entirely — there is nothing left to assert blind.

    @Test
    fun `discogsBuildFieldComparisons returns fifteen comparisons when no confident track match -- all nine read-back plus six pre-existing`() {
        val comparisons = discogsBuildFieldComparisons(song(), candidate())
        assertEquals(15, comparisons.size)
        val fields = comparisons.map { it.field }.toSet()
        assertEquals(
            setOf(
                EnrichmentField.ALBUM,
                EnrichmentField.ALBUM_ARTIST,
                EnrichmentField.YEAR,
                EnrichmentField.LABEL,
                EnrichmentField.CATALOG_NUMBER,
                EnrichmentField.GENRE,
                // Campaign A (Rite of the Answered Witness) — all nine former Full
                // Concordance blind-write fields, now read-back (Tier α: BARCODE/
                // MEDIA/COMPOSER; Tier β: RELEASE_DATE/STYLE/COUNTRY/PRODUCER/
                // ENGINEER/MIXER).
                EnrichmentField.BARCODE,
                EnrichmentField.MEDIA,
                EnrichmentField.COMPOSER,
                EnrichmentField.RELEASE_DATE,
                EnrichmentField.STYLE,
                EnrichmentField.COUNTRY,
                EnrichmentField.PRODUCER,
                EnrichmentField.ENGINEER,
                EnrichmentField.MIXER,
            ),
            fields,
        )
    }

    @Test
    fun `discogsBuildFieldComparisons returns nineteen comparisons when the candidate carries a confident track match`() {
        val comparisons = discogsBuildFieldComparisons(
            song(),
            candidate(matchedTrackTitle = "Track One", matchedTrackNumber = 3, matchedTrackDiscNumber = 1, matchedTrackIsConfident = true),
        )
        assertEquals(19, comparisons.size)
        val fields = comparisons.map { it.field }.toSet()
        assertTrue(EnrichmentField.TITLE in fields)
        assertTrue(EnrichmentField.ARTIST in fields)
        assertTrue(EnrichmentField.TRACK in fields)
        assertTrue(EnrichmentField.DISC in fields)
    }

    // =========================================================================
    // Rite of the Full Concordance, Gate 3 originally offered nine blind-write
    // comparisons (currentValue = null always, no SongEntity readback; isFillable
    // followed fetchedValue alone; isConflict structurally unreachable). Campaign A
    // (Rite of the Answered Witness) closed §16 in two tiers — Tier α (BARCODE/
    // MEDIA/COMPOSER, tests below) and Tier β (RELEASE_DATE/STYLE/COUNTRY/
    // PRODUCER/ENGINEER/MIXER, tests immediately following) — so CONFLICT/MATCH/
    // KEEP_MINE are now reachable for all nine, same as every other field.
    // =========================================================================

    @Test
    fun `RELEASE_DATE is FILL when the song's releaseDate is blank and Discogs offers one`() {
        val comparisons = discogsBuildFieldComparisons(song(releaseDate = null), candidate(releaseDate = "1987-07-15"))
        val releaseDate = comparisons.single { it.field == EnrichmentField.RELEASE_DATE }
        assertNull(releaseDate.currentValue)
        assertEquals("1987-07-15", releaseDate.fetchedValue)
        assertTrue(releaseDate.isFillable)
        assertFalse(releaseDate.isConflict)
        assertEquals(DiscogsFieldOutcome.FILL, releaseDate.outcome)
    }

    @Test
    fun `RELEASE_DATE is NO_DATA, not fillable, when Discogs offered nothing and the song's releaseDate is also blank`() {
        val comparisons = discogsBuildFieldComparisons(song(releaseDate = null), candidate(releaseDate = null))
        val releaseDate = comparisons.single { it.field == EnrichmentField.RELEASE_DATE }
        assertFalse(releaseDate.isFillable)
        assertEquals(DiscogsFieldOutcome.NO_DATA, releaseDate.outcome)
    }

    @Test
    fun `RELEASE_DATE is CONFLICT when the song's releaseDate differs from the candidate's -- compares against SongEntity releaseDate, not releaseYear`() {
        val comparisons = discogsBuildFieldComparisons(
            song(releaseDate = "1986-01-01", releaseYear = 1986),
            candidate(releaseDate = "1987-07-15"),
        )
        val releaseDate = comparisons.single { it.field == EnrichmentField.RELEASE_DATE }
        assertEquals(DiscogsFieldOutcome.CONFLICT, releaseDate.outcome)
        assertTrue(releaseDate.isConflict)
        assertFalse(releaseDate.isFillable)
    }

    @Test
    fun `RELEASE_DATE is MATCH when the song's releaseDate equals the candidate's`() {
        val comparisons = discogsBuildFieldComparisons(
            song(releaseDate = "1987-07-15"),
            candidate(releaseDate = "1987-07-15"),
        )
        val releaseDate = comparisons.single { it.field == EnrichmentField.RELEASE_DATE }
        assertEquals(DiscogsFieldOutcome.MATCH, releaseDate.outcome)
    }

    @Test
    fun `STYLE uses discogsStyleTagValue -- semicolon-space join, distinct from GENRE's comma-space join`() {
        val comparisons = discogsBuildFieldComparisons(song(style = null), candidate(styles = "IDM,Ambient"))
        val style = comparisons.single { it.field == EnrichmentField.STYLE }
        assertEquals("IDM; Ambient", style.fetchedValue)
        assertTrue(style.isFillable)
    }

    @Test
    fun `STYLE is CONFLICT when the song's style differs from the candidate's`() {
        val comparisons = discogsBuildFieldComparisons(song(style = "Downtempo"), candidate(styles = "IDM"))
        val style = comparisons.single { it.field == EnrichmentField.STYLE }
        assertEquals(DiscogsFieldOutcome.CONFLICT, style.outcome)
        assertTrue(style.isConflict)
    }

    @Test
    fun `COUNTRY PRODUCER ENGINEER MIXER read back their live song columns -- BARCODE MEDIA COMPOSER unchanged from Tier alpha`() {
        val comparisons = discogsBuildFieldComparisons(
            song(),
            candidate(
                barcode = "5099902895623",
                media = "Vinyl (Album, Stereo)",
                composer = "Michael Sandison; Marcus Eoin",
                producer = "Boards Of Canada",
                engineer = "Some Engineer",
                mixer = "Some Mixer",
            ),
        )
        assertEquals("UK", comparisons.single { it.field == EnrichmentField.COUNTRY }.fetchedValue)
        assertEquals("5099902895623", comparisons.single { it.field == EnrichmentField.BARCODE }.fetchedValue)
        assertEquals("Vinyl (Album, Stereo)", comparisons.single { it.field == EnrichmentField.MEDIA }.fetchedValue)
        assertEquals("Michael Sandison; Marcus Eoin", comparisons.single { it.field == EnrichmentField.COMPOSER }.fetchedValue)
        assertEquals("Boards Of Canada", comparisons.single { it.field == EnrichmentField.PRODUCER }.fetchedValue)
        assertEquals("Some Engineer", comparisons.single { it.field == EnrichmentField.ENGINEER }.fetchedValue)
        assertEquals("Some Mixer", comparisons.single { it.field == EnrichmentField.MIXER }.fetchedValue)
        // Campaign A (Rite of the Answered Witness): with the song's columns absent
        // (song() defaults), every one of these nine fields carries a null
        // currentValue here — a genuine "column empty" read, not a structural
        // blind-write. See the CONFLICT/MATCH/FILL tests for each field.
        for (field in listOf(
            EnrichmentField.COUNTRY, EnrichmentField.BARCODE, EnrichmentField.MEDIA,
            EnrichmentField.COMPOSER, EnrichmentField.PRODUCER, EnrichmentField.ENGINEER,
            EnrichmentField.MIXER,
        )) {
            assertNull("$field must carry a null currentValue when the song() default is used", comparisons.single { it.field == field }.currentValue)
        }
    }

    @Test
    fun `AW COUNTRY CONFLICT MATCH FILL -- song country reads back live`() {
        val conflict = discogsBuildFieldComparisons(song(country = "US"), candidate(country = "UK")).single { it.field == EnrichmentField.COUNTRY }
        assertEquals(DiscogsFieldOutcome.CONFLICT, conflict.outcome)

        val match = discogsBuildFieldComparisons(song(country = "UK"), candidate(country = "UK")).single { it.field == EnrichmentField.COUNTRY }
        assertEquals(DiscogsFieldOutcome.MATCH, match.outcome)

        val fill = discogsBuildFieldComparisons(song(country = null), candidate(country = "UK")).single { it.field == EnrichmentField.COUNTRY }
        assertTrue(fill.isFillable)
        assertEquals(DiscogsFieldOutcome.FILL, fill.outcome)
    }

    @Test
    fun `AW PRODUCER CONFLICT MATCH FILL -- song producer reads back live`() {
        val conflict = discogsBuildFieldComparisons(song(producer = "Someone Else"), candidate(producer = "Boards Of Canada")).single { it.field == EnrichmentField.PRODUCER }
        assertEquals(DiscogsFieldOutcome.CONFLICT, conflict.outcome)

        val match = discogsBuildFieldComparisons(song(producer = "Boards Of Canada"), candidate(producer = "Boards Of Canada")).single { it.field == EnrichmentField.PRODUCER }
        assertEquals(DiscogsFieldOutcome.MATCH, match.outcome)

        val fill = discogsBuildFieldComparisons(song(producer = null), candidate(producer = "Boards Of Canada")).single { it.field == EnrichmentField.PRODUCER }
        assertTrue(fill.isFillable)
        assertEquals(DiscogsFieldOutcome.FILL, fill.outcome)
    }

    @Test
    fun `AW ENGINEER CONFLICT MATCH FILL -- song engineer reads back live`() {
        val conflict = discogsBuildFieldComparisons(song(engineer = "Someone Else"), candidate(engineer = "Some Engineer")).single { it.field == EnrichmentField.ENGINEER }
        assertEquals(DiscogsFieldOutcome.CONFLICT, conflict.outcome)

        val match = discogsBuildFieldComparisons(song(engineer = "Some Engineer"), candidate(engineer = "Some Engineer")).single { it.field == EnrichmentField.ENGINEER }
        assertEquals(DiscogsFieldOutcome.MATCH, match.outcome)

        val fill = discogsBuildFieldComparisons(song(engineer = null), candidate(engineer = "Some Engineer")).single { it.field == EnrichmentField.ENGINEER }
        assertTrue(fill.isFillable)
        assertEquals(DiscogsFieldOutcome.FILL, fill.outcome)
    }

    @Test
    fun `AW MIXER CONFLICT MATCH FILL -- song mixer reads back live`() {
        val conflict = discogsBuildFieldComparisons(song(mixer = "Someone Else"), candidate(mixer = "Some Mixer")).single { it.field == EnrichmentField.MIXER }
        assertEquals(DiscogsFieldOutcome.CONFLICT, conflict.outcome)

        val match = discogsBuildFieldComparisons(song(mixer = "Some Mixer"), candidate(mixer = "Some Mixer")).single { it.field == EnrichmentField.MIXER }
        assertEquals(DiscogsFieldOutcome.MATCH, match.outcome)

        val fill = discogsBuildFieldComparisons(song(mixer = null), candidate(mixer = "Some Mixer")).single { it.field == EnrichmentField.MIXER }
        assertTrue(fill.isFillable)
        assertEquals(DiscogsFieldOutcome.FILL, fill.outcome)
    }

    // =========================================================================
    // Campaign A (Rite of the Answered Witness) — Tier α, Gate 2 — BARCODE/MEDIA/
    // COMPOSER CONFLICT/MATCH/FILL coverage, now that they read back live
    // SongEntity columns (song.albumBarcode/song.albumMedia/song.composer).
    // Mirrors the LABEL CONFLICT/MATCH/FILL tests above (`a read-back field ...`).
    // =========================================================================

    @Test
    fun `AW BARCODE CONFLICT -- song albumBarcode is non-blank and differs from the candidate barcode`() {
        val comparisons = discogsBuildFieldComparisons(
            song(albumBarcode = "0000000000000"),
            candidate(barcode = "5099902895623"),
        )
        val barcode = comparisons.single { it.field == EnrichmentField.BARCODE }
        assertEquals(DiscogsFieldOutcome.CONFLICT, barcode.outcome)
        assertTrue(barcode.isConflict)
        assertFalse("a conflict is never fillable", barcode.isFillable)
    }

    @Test
    fun `AW BARCODE MATCH -- song albumBarcode equals the candidate barcode`() {
        val comparisons = discogsBuildFieldComparisons(
            song(albumBarcode = "5099902895623"),
            candidate(barcode = "5099902895623"),
        )
        val barcode = comparisons.single { it.field == EnrichmentField.BARCODE }
        assertEquals(DiscogsFieldOutcome.MATCH, barcode.outcome)
        assertFalse(barcode.isFillable)
        assertFalse(barcode.isConflict)
    }

    @Test
    fun `AW BARCODE FILL -- song albumBarcode is blank and the candidate offers one`() {
        val comparisons = discogsBuildFieldComparisons(
            song(albumBarcode = null),
            candidate(barcode = "5099902895623"),
        )
        val barcode = comparisons.single { it.field == EnrichmentField.BARCODE }
        assertNull(barcode.currentValue)
        assertEquals("5099902895623", barcode.fetchedValue)
        assertTrue(barcode.isFillable)
        assertEquals(DiscogsFieldOutcome.FILL, barcode.outcome)
    }

    @Test
    fun `AW MEDIA CONFLICT -- song albumMedia is non-blank and differs from the candidate media`() {
        val comparisons = discogsBuildFieldComparisons(
            song(albumMedia = "CD"),
            candidate(media = "Vinyl (Album, Stereo)"),
        )
        val media = comparisons.single { it.field == EnrichmentField.MEDIA }
        assertEquals(DiscogsFieldOutcome.CONFLICT, media.outcome)
        assertTrue(media.isConflict)
        assertFalse(media.isFillable)
    }

    @Test
    fun `AW MEDIA MATCH -- song albumMedia equals the candidate media`() {
        val comparisons = discogsBuildFieldComparisons(
            song(albumMedia = "Vinyl (Album, Stereo)"),
            candidate(media = "Vinyl (Album, Stereo)"),
        )
        val media = comparisons.single { it.field == EnrichmentField.MEDIA }
        assertEquals(DiscogsFieldOutcome.MATCH, media.outcome)
        assertFalse(media.isFillable)
        assertFalse(media.isConflict)
    }

    @Test
    fun `AW MEDIA FILL -- song albumMedia is blank and the candidate offers one`() {
        val comparisons = discogsBuildFieldComparisons(
            song(albumMedia = null),
            candidate(media = "Vinyl (Album, Stereo)"),
        )
        val media = comparisons.single { it.field == EnrichmentField.MEDIA }
        assertNull(media.currentValue)
        assertEquals("Vinyl (Album, Stereo)", media.fetchedValue)
        assertTrue(media.isFillable)
        assertEquals(DiscogsFieldOutcome.FILL, media.outcome)
    }

    @Test
    fun `AW COMPOSER CONFLICT -- song composer is non-blank and differs from the candidate composer`() {
        val comparisons = discogsBuildFieldComparisons(
            song(composer = "My Own Composer"),
            candidate(composer = "Michael Sandison; Marcus Eoin"),
        )
        val composer = comparisons.single { it.field == EnrichmentField.COMPOSER }
        assertEquals(DiscogsFieldOutcome.CONFLICT, composer.outcome)
        assertTrue(composer.isConflict)
        assertFalse(composer.isFillable)
    }

    @Test
    fun `AW COMPOSER MATCH -- song composer equals the candidate composer`() {
        val comparisons = discogsBuildFieldComparisons(
            song(composer = "Michael Sandison; Marcus Eoin"),
            candidate(composer = "Michael Sandison; Marcus Eoin"),
        )
        val composer = comparisons.single { it.field == EnrichmentField.COMPOSER }
        assertEquals(DiscogsFieldOutcome.MATCH, composer.outcome)
        assertFalse(composer.isFillable)
        assertFalse(composer.isConflict)
    }

    @Test
    fun `AW COMPOSER FILL -- song composer is blank and the candidate offers one`() {
        val comparisons = discogsBuildFieldComparisons(
            song(composer = null),
            candidate(composer = "Michael Sandison; Marcus Eoin"),
        )
        val composer = comparisons.single { it.field == EnrichmentField.COMPOSER }
        assertNull(composer.currentValue)
        assertEquals("Michael Sandison; Marcus Eoin", composer.fetchedValue)
        assertTrue(composer.isFillable)
        assertEquals(DiscogsFieldOutcome.FILL, composer.outcome)
    }

    // =========================================================================
    // outcome / isConflict -- SHAPE-mirror of EnrichmentVerdictClassifier.FieldOutcome,
    // exercised on the pre-existing read-back fields where CONFLICT/MATCH are
    // actually reachable.
    // =========================================================================

    @Test
    fun `a read-back field with matching current and fetched values classifies as MATCH, not FILL`() {
        val comparisons = discogsBuildFieldComparisons(song(recordLabel = "Warp Records"), candidate(labels = "Warp Records"))
        val label = comparisons.single { it.field == EnrichmentField.LABEL }
        assertEquals(DiscogsFieldOutcome.MATCH, label.outcome)
        assertFalse(label.isFillable)
        assertFalse(label.isConflict)
    }

    @Test
    fun `a read-back field with a DIFFERING non-blank current and fetched value classifies as CONFLICT`() {
        val comparisons = discogsBuildFieldComparisons(song(recordLabel = "My Own Label"), candidate(labels = "Warp Records"))
        val label = comparisons.single { it.field == EnrichmentField.LABEL }
        assertEquals(DiscogsFieldOutcome.CONFLICT, label.outcome)
        assertTrue(label.isConflict)
        assertFalse("a conflict is never fillable -- no toggle-free overwrite", label.isFillable)
    }

    @Test
    fun `a read-back field with no fetched value and a blank current value is NO_DATA, not KEEP_MINE`() {
        val comparisons = discogsBuildFieldComparisons(song(recordLabel = null), candidate(labels = ""))
        val label = comparisons.single { it.field == EnrichmentField.LABEL }
        assertEquals(DiscogsFieldOutcome.NO_DATA, label.outcome)
    }

    @Test
    fun `a read-back field with a non-blank current value and no fetched value is KEEP_MINE`() {
        val comparisons = discogsBuildFieldComparisons(song(recordLabel = "My Own Label"), candidate(labels = ""))
        val label = comparisons.single { it.field == EnrichmentField.LABEL }
        assertEquals(DiscogsFieldOutcome.KEEP_MINE, label.outcome)
    }

    @Test
    fun `conflictFields on the built candidate surfaces only the CONFLICT subset`() {
        val built = discogsBuildCandidate(
            song(recordLabel = "My Own Label"),
            listOf(candidate(labels = "Warp Records")),
        )
        assertTrue(EnrichmentField.LABEL in built.conflictFields)
        // Every non-conflicting field (song() defaults for everything else) must
        // be absent from conflictFields — including all nine formerly blind-write
        // Full Concordance fields, now read-back per Campaign A.
        assertFalse(EnrichmentField.RELEASE_DATE in built.conflictFields)
        assertFalse(EnrichmentField.STYLE in built.conflictFields)
        assertFalse(EnrichmentField.COUNTRY in built.conflictFields)
        assertFalse(EnrichmentField.BARCODE in built.conflictFields)
        assertFalse(EnrichmentField.MEDIA in built.conflictFields)
        assertFalse(EnrichmentField.COMPOSER in built.conflictFields)
        assertFalse(EnrichmentField.PRODUCER in built.conflictFields)
        assertFalse(EnrichmentField.ENGINEER in built.conflictFields)
        assertFalse(EnrichmentField.MIXER in built.conflictFields)
    }

    // =========================================================================
    // discogsStyleTagValue
    // =========================================================================

    @Test
    fun `discogsStyleTagValue joins multiple styles with semicolon-space`() {
        assertEquals("IDM; Ambient", discogsStyleTagValue("IDM,Ambient"))
    }

    @Test
    fun `discogsStyleTagValue trims whitespace around each entry`() {
        assertEquals("IDM; Ambient", discogsStyleTagValue(" IDM , Ambient "))
    }

    @Test
    fun `discogsStyleTagValue returns null for blank or empty input`() {
        assertNull(discogsStyleTagValue(""))
        assertNull(discogsStyleTagValue("   "))
        assertNull(discogsStyleTagValue(",,,"))
    }

    // =========================================================================
    // Track-level fields (TITLE/ARTIST/TRACK/DISC) — Regent Ruling ("A.
    // TRACK-LEVEL matcher + fields") — the fidelity guardrail, enforced by
    // whether these comparisons are even CONSTRUCTED at all.
    // =========================================================================

    @Test
    fun `track-level fields are OMITTED entirely when matchedTrackIsConfident is false — low-confidence leaves empty`() {
        val comparisons = discogsBuildFieldComparisons(
            song(),
            candidate(matchedTrackTitle = "Track One", matchedTrackNumber = 3, matchedTrackIsConfident = false),
        )
        val fields = comparisons.map { it.field }.toSet()
        assertFalse(EnrichmentField.TITLE in fields)
        assertFalse(EnrichmentField.ARTIST in fields)
        assertFalse(EnrichmentField.TRACK in fields)
        assertFalse(EnrichmentField.DISC in fields)
    }

    @Test
    fun `TRACK and DISC compare the song's live track-disc numbers against the matched track's parsed position`() {
        val comparisons = discogsBuildFieldComparisons(
            song(trackNumber = null, discNumber = null),
            candidate(matchedTrackNumber = 3, matchedTrackDiscNumber = 2, matchedTrackIsConfident = true),
        )
        val track = comparisons.single { it.field == EnrichmentField.TRACK }
        assertNull(track.currentValue)
        assertEquals("3", track.fetchedValue)
        assertTrue(track.isFillable)

        val disc = comparisons.single { it.field == EnrichmentField.DISC }
        assertNull(disc.currentValue)
        assertEquals("2", disc.fetchedValue)
        assertTrue(disc.isFillable)
    }

    @Test
    fun `TITLE and ARTIST compare the song's live values against the matched track's own title-artist`() {
        val comparisons = discogsBuildFieldComparisons(
            song(title = "", artist = ""),
            candidate(
                matchedTrackTitle = "Track One",
                matchedTrackArtist = "Boards Of Canada",
                matchedTrackIsConfident = true,
            ),
        )
        val title = comparisons.single { it.field == EnrichmentField.TITLE }
        assertEquals("Track One", title.fetchedValue)
        assertTrue(title.isFillable)

        val artist = comparisons.single { it.field == EnrichmentField.ARTIST }
        assertEquals("Boards Of Canada", artist.fetchedValue)
        assertTrue(artist.isFillable)
    }

    @Test
    fun `TRACK is NEVER fillable when the song already carries a non-blank track number`() {
        val comparisons = discogsBuildFieldComparisons(
            song(trackNumber = 5),
            candidate(matchedTrackNumber = 3, matchedTrackIsConfident = true),
        )
        val track = comparisons.single { it.field == EnrichmentField.TRACK }
        assertEquals("5", track.currentValue)
        assertFalse(track.isFillable)
    }

    @Test
    fun `LABEL is fillable when the song's recordLabel is blank and Discogs offers one`() {
        val comparisons = discogsBuildFieldComparisons(song(recordLabel = null), candidate(labels = "Warp Records"))
        val label = comparisons.single { it.field == EnrichmentField.LABEL }
        assertNull(label.currentValue)
        assertEquals("Warp Records", label.fetchedValue)
        assertTrue(label.isFillable)
    }

    @Test
    fun `LABEL is NEVER fillable when the song already carries a non-blank recordLabel — CL-INV-2 fill-empty-only`() {
        val comparisons = discogsBuildFieldComparisons(
            song(recordLabel = "My Own Label"),
            candidate(labels = "Warp Records"),
        )
        val label = comparisons.single { it.field == EnrichmentField.LABEL }
        assertEquals("My Own Label", label.currentValue)
        assertFalse(
            "a non-blank differing current value classifies CONFLICT, not FILL — isFillable stays false " +
                "regardless of §2.7's separate, listener-ratified conflict-overwrite toggle (isConflict/conflictFields)",
            label.isFillable,
        )
    }

    @Test
    fun `CATALOG_NUMBER is fillable when blank and Discogs offers one`() {
        val comparisons = discogsBuildFieldComparisons(
            song(albumCatalogNumber = null),
            candidate(catalogNumber = "WARPCD177"),
        )
        val catalogNumber = comparisons.single { it.field == EnrichmentField.CATALOG_NUMBER }
        assertTrue(catalogNumber.isFillable)
        assertEquals("WARPCD177", catalogNumber.fetchedValue)
    }

    @Test
    fun `CATALOG_NUMBER is not fillable when Discogs offers none`() {
        val comparisons = discogsBuildFieldComparisons(
            song(albumCatalogNumber = null),
            candidate(catalogNumber = null),
        )
        val catalogNumber = comparisons.single { it.field == EnrichmentField.CATALOG_NUMBER }
        assertNull(catalogNumber.fetchedValue)
        assertFalse(catalogNumber.isFillable)
    }

    @Test
    fun `GENRE is fillable and uses the comma-space-joined genres list`() {
        val comparisons = discogsBuildFieldComparisons(
            song(genre = null),
            candidate(genres = "Electronic,Ambient"),
        )
        val genre = comparisons.single { it.field == EnrichmentField.GENRE }
        assertTrue(genre.isFillable)
        assertEquals("Electronic, Ambient", genre.fetchedValue)
    }

    @Test
    fun `GENRE is NEVER fillable when the song already carries a genre tag`() {
        val comparisons = discogsBuildFieldComparisons(
            song(genre = "Rock"),
            candidate(genres = "Electronic"),
        )
        val genre = comparisons.single { it.field == EnrichmentField.GENRE }
        assertEquals("Rock", genre.currentValue)
        assertFalse(genre.isFillable)
    }

    @Test
    fun `YEAR compares the song's live releaseYear against the candidate's own year string`() {
        val comparisons = discogsBuildFieldComparisons(song(releaseYear = null), candidate(year = "2002"))
        val year = comparisons.single { it.field == EnrichmentField.YEAR }
        assertNull(year.currentValue)
        assertEquals("2002", year.fetchedValue)
        assertTrue(year.isFillable)
    }

    // =========================================================================
    // discogsConfidenceTier — [P0, Logis + Scrutator] Veritas remediation
    // ("no boundary tests existed for the SINGLE source of truth
    // confidenceLabel/confidenceColor/confidenceTierChipLabel/the tier-chip
    // row all now derive through"). Boundary values at the 0.6 threshold,
    // isExactMatch's own short-circuit priority, and the NaN degenerate case.
    // =========================================================================

    @Test
    fun `discogsConfidenceTier at exactly the 0-6 boundary is POSSIBLE`() {
        assertEquals(DiscogsConfidenceTier.POSSIBLE, discogsConfidenceTier(relevance = 0.6, isExactMatch = false))
    }

    @Test
    fun `discogsConfidenceTier just below the 0-6 boundary is WEAK`() {
        assertEquals(DiscogsConfidenceTier.WEAK, discogsConfidenceTier(relevance = 0.5999999999, isExactMatch = false))
    }

    @Test
    fun `discogsConfidenceTier isExactMatch short-circuits to EXACT regardless of a low relevance`() {
        assertEquals(DiscogsConfidenceTier.EXACT, discogsConfidenceTier(relevance = 0.0, isExactMatch = true))
    }

    @Test
    fun `discogsConfidenceTier isExactMatch short-circuits to EXACT even above the 0-6 boundary`() {
        assertEquals(DiscogsConfidenceTier.EXACT, discogsConfidenceTier(relevance = 0.95, isExactMatch = true))
    }

    @Test
    fun `discogsConfidenceTier with NaN relevance and isExactMatch false falls to WEAK`() {
        // Every IEEE-754 comparison against NaN (including >=) is false, so
        // `relevance >= 0.6` never matches -- the `when` falls through to the
        // `else -> WEAK` branch, never throws and never silently reads as a
        // confident match.
        assertEquals(DiscogsConfidenceTier.WEAK, discogsConfidenceTier(relevance = Double.NaN, isExactMatch = false))
    }

    // =========================================================================
    // discogsConfidenceTier NO_MATCH — Rite of the Faithful Concordance, Gate 2
    // (FC-6). `memory/proposed/campaign_rite_of_the_faithful_concordance.md`
    // §4 G2, §5 FC-6. hasCandidates = false short-circuits to NO_MATCH BEFORE
    // the isExactMatch/relevance checks, so a genuine no-candidate row (whose
    // relevance/isExactMatch are discogsBuildCandidate's own fabricated
    // 0.0/false defaults) never falls into WEAK by coincidence.
    // =========================================================================

    @Test
    fun `discogsConfidenceTier with hasCandidates=false is NO_MATCH, regardless of relevance or isExactMatch`() {
        assertEquals(DiscogsConfidenceTier.NO_MATCH, discogsConfidenceTier(relevance = 0.0, isExactMatch = false, hasCandidates = false))
    }

    @Test
    fun `discogsConfidenceTier hasCandidates=false short-circuits even when relevance and isExactMatch would otherwise read EXACT`() {
        // Proves the hasCandidates check runs FIRST -- a caller can never
        // accidentally get EXACT out of a genuinely no-candidate row just
        // because the fabricated relevance/isExactMatch happened to look
        // confident.
        assertEquals(DiscogsConfidenceTier.NO_MATCH, discogsConfidenceTier(relevance = 0.95, isExactMatch = true, hasCandidates = false))
    }

    @Test
    fun `discogsConfidenceTier hasCandidates defaults to true, every pre-G2 call site unaffected`() {
        assertEquals(DiscogsConfidenceTier.EXACT, discogsConfidenceTier(relevance = 0.0, isExactMatch = true))
        assertEquals(DiscogsConfidenceTier.POSSIBLE, discogsConfidenceTier(relevance = 0.6, isExactMatch = false))
        assertEquals(DiscogsConfidenceTier.WEAK, discogsConfidenceTier(relevance = 0.1, isExactMatch = false))
    }

    @Test
    fun `a no-match built candidate (discogsBuildCandidate against emptyList) derives NO_MATCH via its own candidates emptiness`() {
        val built = discogsBuildCandidate(song(), emptyList())
        assertTrue(built.candidates.isEmpty())
        assertEquals(
            DiscogsConfidenceTier.NO_MATCH,
            discogsConfidenceTier(built.relevance, built.isExactMatch, built.candidates.isNotEmpty()),
        )
    }

    // =========================================================================
    // DiscogsReviewCandidate.hasCandidates — [P1, Logis + Juris] Veritas
    // remediation (Rite of the Faithful Concordance, Gate 2, "close the
    // incomplete seam migration"). The ONE derivation every no-match
    // classification site (confidenceLabel/confidenceColor, discogsConfidenceTier's
    // own call sites, and DiscogsReviewViewModel.fillAll's tier filter) now
    // keys off, instead of independently re-spelling `candidates.isNotEmpty()`.
    // =========================================================================

    @Test
    fun `hasCandidates is false for a no-match built candidate, true once a real candidate is present`() {
        val noMatch = discogsBuildCandidate(song(), emptyList())
        val matched = discogsBuildCandidate(song(), listOf(candidate()))
        assertFalse(noMatch.hasCandidates)
        assertTrue(matched.hasCandidates)
    }

    @Test
    fun `fillAll(WEAK)'s own tier filter -- discogsConfidenceTier keyed on hasCandidates -- never classifies a no-match row as WEAK even if it carried dispatchable fields`() {
        // [P1, Logis + Juris] Veritas remediation — DiscogsReviewViewModel.fillAll's
        // tier filter (line ~507) now reads `it.hasCandidates`, the SAME
        // derivation this test exercises directly. A real no-match row's
        // `comparisons` (and therefore `bulkDispatchFields`) are always
        // empty, so fillAll's OWN preceding `bulkDispatchFields.isNotEmpty()`
        // filter already excludes it upstream — this test proves the tier
        // classification itself is also correct, independent of that
        // upstream filter, so a future change that ever gave a no-match row
        // dispatchable fields could not silently resurrect a WEAK
        // misclassification here.
        val noMatchWithHypotheticalFields = discogsBuildCandidate(song(), emptyList())
            .copy(comparisons = listOf(DiscogsFieldComparison(EnrichmentField.LABEL, null, "Warp Records")))
        assertTrue(
            "a no-match candidate's own relevance defaults to a fabricated 0.0, which " +
                "WOULD read WEAK if hasCandidates were forgotten -- the exact bug this fixes",
            noMatchWithHypotheticalFields.fillableFields.isNotEmpty(),
        )
        assertEquals(
            "the tier classification at fillAll's own call site must read NO_MATCH, " +
                "never WEAK, regardless of whether this candidate carries dispatchable fields",
            DiscogsConfidenceTier.NO_MATCH,
            discogsConfidenceTier(
                noMatchWithHypotheticalFields.relevance,
                noMatchWithHypotheticalFields.isExactMatch,
                noMatchWithHypotheticalFields.hasCandidates,
            ),
        )
    }

    @Test
    fun `fillableFields on the built candidate reflects only the actually-fillable subset`() {
        val built = discogsBuildCandidate(
            song(album = "", albumArtist = null, releaseYear = null, recordLabel = "Already Set", albumCatalogNumber = null, genre = null),
            listOf(candidate()),
        )
        // LABEL is the one field with a non-blank current value -- must be excluded.
        assertFalse(EnrichmentField.LABEL in built.fillableFields)
        assertTrue(EnrichmentField.ALBUM in built.fillableFields)
        assertTrue(EnrichmentField.CATALOG_NUMBER in built.fillableFields)
        assertTrue(EnrichmentField.GENRE in built.fillableFields)
    }

    // -- Common Measure: outcome agrees under the shared tag fold ---------------

    @Test
    fun `outcome is MATCH when the values differ only by case, edge spaces or accent`() {
        for ((mine, theirs) in listOf(
            "warp records" to "Warp Records",
            " Warp Records " to "Warp Records",
            "Beyonc\u00E9" to "Beyonce",
        )) {
            for (field in listOf(EnrichmentField.GENRE, EnrichmentField.ALBUM_ARTIST)) {
                val cmp = DiscogsFieldComparison(field, currentValue = mine, fetchedValue = theirs)
                assertEquals("$field '$mine' vs '$theirs'", DiscogsFieldOutcome.MATCH, cmp.outcome)
                assertFalse(cmp.isConflict)
                assertFalse(cmp.isFillable)
            }
        }
    }

    @Test
    fun `outcome stays CONFLICT for a real difference, an apostrophe-glyph-only one included`() {
        val cmp = DiscogsFieldComparison(EnrichmentField.GENRE, currentValue = "Rock", fetchedValue = "Jazz")
        assertEquals(DiscogsFieldOutcome.CONFLICT, cmp.outcome)
        assertEquals(
            DiscogsFieldOutcome.CONFLICT,
            DiscogsFieldComparison(EnrichmentField.GENRE, currentValue = "Don't", fetchedValue = "Dont").outcome,
        )
        assertEquals(
            DiscogsFieldOutcome.CONFLICT,
            DiscogsFieldComparison(EnrichmentField.GENRE, currentValue = "Don\u2019t", fetchedValue = "Don't").outcome,
        )
    }

    @Test
    fun `a candidate whose label differs only by case has no conflict or fill on LABEL`() {
        val comparisons = discogsBuildFieldComparisons(
            song(recordLabel = "don't panic records"),
            candidate(labels = "Don't Panic Records"),
        )
        val label = comparisons.single { it.field == EnrichmentField.LABEL }
        assertEquals(DiscogsFieldOutcome.MATCH, label.outcome)
    }
}
