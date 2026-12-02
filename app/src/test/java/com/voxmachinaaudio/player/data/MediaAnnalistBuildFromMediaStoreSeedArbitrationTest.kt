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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Honored Witnesses G3 post-audit (J-P1) regression: APEv2-derived `trackNumber`,
 * `discNumber`, and `albumArtist` must survive the [MediaAnnalist.buildFromMediaStoreSeed]
 * arbitration. Prior to the closure, the inline `.copy()` block dropped all three fields,
 * silently discarding APEv2 enrichment on every WavPack MS-seeded row (which is the de
 * facto path because MediaStore can't decode WavPack reliably).
 *
 * The arbitration logic was extracted to [MediaAnnalist.arbitrateMsSeed] to enable this
 * pure-JVM test without requiring the Uri.parse-bearing call path. Exercise the cascade
 * directly: extractor-non-null override, MS-supplied survival on extractor-null, and
 * extractor-wins on conflict.
 */
class MediaAnnalistBuildFromMediaStoreSeedArbitrationTest {

    private fun msSeedEntity(
        trackNumber: Int? = null,
        discNumber: Int? = null,
        albumArtist: String? = null,
        compressionType: String? = null,
    ) = SongEntity(
        id = 1L,
        title = "MS-Title",
        artist = "MS-Artist",
        album = "MS-Album",
        albumId = 0L,
        durationMs = 0L,
        uri = "content://media/external/audio/media/1",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "ms://album/1",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        mimeType = null,
        trackNumber = trackNumber,
        discNumber = discNumber,
        albumArtist = albumArtist,
        fileName = "track.wv",
        compressionType = compressionType,
    )

    private fun trackMeta(
        trackNumber: Int? = null,
        discNumber: Int? = null,
        albumArtist: String? = null,
        compressionType: String? = "WVDSD",
    ) = TrackMetadata(
        title = "X-Title",
        artist = "X-Artist",
        album = "X-Album",
        durationMs = 60_000L,
        mimeType = "audio/x-wavpack",
        bitDepth = null,
        sampleRate = 2_822_400,
        year = 2014,
        trackNumber = trackNumber,
        discNumber = discNumber,
        albumArtist = albumArtist,
        compressionType = compressionType,
    )

    @Test
    fun apev2_track_disc_albumArtist_survive_ms_seed_arbitration() {
        val annalist = MediaAnnalist()
        val seed = msSeedEntity(trackNumber = null, discNumber = null, albumArtist = null)
        val meta = trackMeta(trackNumber = 7, discNumber = 2, albumArtist = "AA-from-APEv2")
        val result = annalist.arbitrateMsSeed(seed, meta)
        assertEquals(7, result.trackNumber)
        assertEquals(2, result.discNumber)
        assertEquals("AA-from-APEv2", result.albumArtist)
    }

    @Test
    fun ms_supplied_values_preserved_when_extractor_returns_null_for_these_fields() {
        // ?:-cascade discipline: extractor null → MS-supplied value survives.
        val annalist = MediaAnnalist()
        val seed = msSeedEntity(trackNumber = 3, discNumber = 1, albumArtist = "AA-from-MS")
        val meta = trackMeta(trackNumber = null, discNumber = null, albumArtist = null)
        val result = annalist.arbitrateMsSeed(seed, meta)
        assertEquals(3, result.trackNumber)
        assertEquals(1, result.discNumber)
        assertEquals("AA-from-MS", result.albumArtist)
    }

    @Test
    fun extractor_wins_when_both_sources_supply_value() {
        // ?:-cascade: extractor non-null overrides MS-supplied value.
        val annalist = MediaAnnalist()
        val seed = msSeedEntity(trackNumber = 99, discNumber = 99, albumArtist = "AA-stale")
        val meta = trackMeta(trackNumber = 7, discNumber = 2, albumArtist = "AA-from-APEv2")
        val result = annalist.arbitrateMsSeed(seed, meta)
        assertEquals(7, result.trackNumber)
        assertEquals(2, result.discNumber)
        assertEquals("AA-from-APEv2", result.albumArtist)
    }

    @Test
    fun compressionType_arbitration_unchanged_by_J_P1_closure() {
        // Regression guard: the J-P1 closure adds three new ?:-cascade lines, but the
        // pre-existing compressionType cascade must remain intact (Folded Cadence G1).
        val annalist = MediaAnnalist()
        val seed = msSeedEntity(compressionType = null)
        val meta = trackMeta(compressionType = "WVDSD")
        assertEquals("WVDSD", annalist.arbitrateMsSeed(seed, meta).compressionType)

        // Extractor null → seed value survives.
        val seedWithCt = msSeedEntity(compressionType = "DST ")
        val metaNullCt = trackMeta(compressionType = null)
        assertEquals("DST ", annalist.arbitrateMsSeed(seedWithCt, metaNullCt).compressionType)
    }

    @Test
    fun seed_durationMs_preserved_when_extractor_returns_zero() {
        // Census Gate 6 invariant — exercised here as a peer-arbitration sanity check
        // alongside the J-P1 additions to confirm we did not regress the cascade shape.
        val annalist = MediaAnnalist()
        val seed = msSeedEntity().copy(durationMs = 123_456L)
        val meta = trackMeta().copy(durationMs = 0L)
        assertEquals(123_456L, annalist.arbitrateMsSeed(seed, meta).durationMs)
    }

    @Test
    fun apic_locators_direct_override_not_cascade() {
        // APIC fields are direct-override (not ?:-cascade) — extractor null clears them.
        val annalist = MediaAnnalist()
        val seed = msSeedEntity().copy(apicOffset = 999L, apicSize = 1234)
        val meta = trackMeta().copy(apicOffset = null, apicSize = null)
        val result = annalist.arbitrateMsSeed(seed, meta)
        assertNull(result.apicOffset)
        assertNull(result.apicSize)
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Rite of the Gilded Lineage — Phase 2 (Attestation) regression tests.
    // T-I2: arbitrateMsSeed preserves MS truth when witness is null (3 fields × 2 scenarios).
    // T-I6: empty-string from MS preserved verbatim; never replaced with "<unknown>".
    // T-I7: SongEntity.title/artist/album remain non-null end-to-end (Kotlin type-safe).
    // ─────────────────────────────────────────────────────────────────────────────

    /** T-I2 (title witness-wins): extractor title overrides MS seed. */
    @Test
    fun ti2_title_witnessWins() {
        val seed = msSeedEntity().copy(title = "MS-Pink Floyd")
        val meta = trackMeta().copy(title = "Witness-DSOTM")
        assertEquals("Witness-DSOTM", MediaAnnalist().arbitrateMsSeed(seed, meta).title)
    }

    /** T-I2 (title seed-wins): null witness → MS-supplied title survives (Charter A1). */
    @Test
    fun ti2_title_seedSurvivesNullWitness() {
        val seed = msSeedEntity().copy(title = "MS-Pink Floyd")
        val meta = trackMeta().copy(title = null)
        assertEquals("MS-Pink Floyd", MediaAnnalist().arbitrateMsSeed(seed, meta).title)
    }

    /** T-I2 (artist witness-wins): extractor artist overrides MS seed. */
    @Test
    fun ti2_artist_witnessWins() {
        val seed = msSeedEntity().copy(artist = "MS-Stale")
        val meta = trackMeta().copy(artist = "Witness-Real")
        assertEquals("Witness-Real", MediaAnnalist().arbitrateMsSeed(seed, meta).artist)
    }

    /** T-I2 (artist seed-wins): null witness → MS-supplied artist survives. */
    @Test
    fun ti2_artist_seedSurvivesNullWitness() {
        val seed = msSeedEntity().copy(artist = "Pink Floyd")
        val meta = trackMeta().copy(artist = null)
        assertEquals("Pink Floyd", MediaAnnalist().arbitrateMsSeed(seed, meta).artist)
    }

    /** T-I2 (album witness-wins): extractor album overrides MS seed. */
    @Test
    fun ti2_album_witnessWins() {
        val seed = msSeedEntity().copy(album = "MS-Old")
        val meta = trackMeta().copy(album = "Witness-Current")
        assertEquals("Witness-Current", MediaAnnalist().arbitrateMsSeed(seed, meta).album)
    }

    /** T-I2 (album seed-wins): null witness → MS-supplied album survives. */
    @Test
    fun ti2_album_seedSurvivesNullWitness() {
        val seed = msSeedEntity().copy(album = "MS-DSOTM")
        val meta = trackMeta().copy(album = null)
        assertEquals("MS-DSOTM", MediaAnnalist().arbitrateMsSeed(seed, meta).album)
    }

    /**
     * T-I6 doctrinal pin: when MS supplies empty-string `""` AND witness yields null, persist
     * `""` verbatim — never replace with `"<unknown>"`. The forge does not lie to make
     * MediaStore look complete (Charter A1).
     */
    @Test
    fun ti6_emptyStringSeed_nullWitness_preservedVerbatim() {
        val annalist = MediaAnnalist()
        val seed = msSeedEntity().copy(title = "", artist = "", album = "")
        val meta = trackMeta().copy(title = null, artist = null, album = null)
        val result = annalist.arbitrateMsSeed(seed, meta)
        assertEquals("", result.title)
        assertEquals("", result.artist)
        assertEquals("", result.album)
    }

    /**
     * T-I7 regression: the cascade returns non-null `String` (Kotlin type-safe). SongEntity
     * column non-null contract preserved — `String? ?: String` resolves to `String`.
     */
    @Test
    fun ti7_arbitrateMsSeedAlwaysProducesNonNullTitleArtistAlbum() {
        val seed = msSeedEntity()
        // Witness yields null on all three text fields.
        val meta = trackMeta().copy(title = null, artist = null, album = null)
        val result = MediaAnnalist().arbitrateMsSeed(seed, meta)
        // SongEntity columns are non-null Strings — compiler enforces this; the assertions
        // below verify the cascade resolved to the MS-seed columns (T-I7 contract).
        assertEquals("MS-Title", result.title)
        assertEquals("MS-Artist", result.artist)
        assertEquals("MS-Album", result.album)
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Rite of the Ordinal Witness — O-I3 MS-seed arbitration documentation.
    // Extractor now returns non-null trackNumber for FLAC/OGG/Opus (Gate 1).
    // The ?:-cascade means extractor wins over MS-seed when non-null (Charter A1).
    // P2-Logis closure (arbitration behavioral documentation).
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * O-I3 / P2-Logis: FLAC extractor returns `meta.trackNumber=5`; MS entity has
     * `entity.trackNumber=null`. After arbitration, persisted `trackNumber=5`.
     * Extractor wins: Charter A1 (forge witness > MS column).
     */
    @Test
    fun ordinal_witness_extractor_trackNumber_wins_over_null_ms_seed() {
        val annalist = MediaAnnalist()
        val seed = msSeedEntity(trackNumber = null)
        // Simulate FLAC extractor now returning non-null trackNumber (Gate 1 change).
        val meta = trackMeta(trackNumber = 5, compressionType = null).copy(
            mimeType = "audio/flac",
            sampleRate = 44100,
        )
        val result = annalist.arbitrateMsSeed(seed, meta)
        assertEquals(5, result.trackNumber)
    }

    /**
     * O-I3 / P2-Logis: extractor returns `meta.trackNumber=null` (e.g., untagged FLAC);
     * MS entity has `entity.trackNumber=3`. After arbitration, persisted `trackNumber=3`.
     * MS wins when extractor is null.
     */
    @Test
    fun ordinal_witness_ms_trackNumber_survives_when_extractor_is_null() {
        val annalist = MediaAnnalist()
        val seed = msSeedEntity(trackNumber = 3)
        val meta = trackMeta(trackNumber = null, compressionType = null).copy(
            mimeType = "audio/flac",
            sampleRate = 44100,
        )
        val result = annalist.arbitrateMsSeed(seed, meta)
        assertEquals(3, result.trackNumber)
    }
}
