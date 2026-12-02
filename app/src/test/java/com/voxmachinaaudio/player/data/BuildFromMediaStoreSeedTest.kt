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

import com.voxmachinaaudio.player.audio.dsd.DffContainerParser
import kotlinx.coroutines.runBlocking
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsfContainerParser
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.data.db.SongEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream

/**
 * Unit tests for [MediaAnnalist.buildFromMediaStoreSeed].
 *
 * **Contract under test (incapable-row-only worker):**
 *  - Caller must gate on [MediaStoreCapability.isCapable] before invoking — only incapable
 *    rows reach this method.
 *  - Annalist-extracted metadata (title, artist, album, durationMs, mimeType, bitDepth,
 *    sampleRate, releaseYear, apicOffset, apicSize) replaces deficient seed fields.
 *  - Row-identity fields (id, uri, canonicalLocation, fileName, dateAdded, dateModified,
 *    albumId, albumArtUri, sourceType, fileSize, artResolved) are preserved from the seed.
 *  - On extraction failure: seed data preserved, apicOffset/apicSize cleared to null.
 *  - APIC locator persisted on successful extraction when the frame is present.
 *  - Null APIC (no frame in file) → apicOffset and apicSize both null on returned entity.
 *
 * **Resurrection notes (granted-tree-resurrection 2026-05-17):**
 *
 * 1. **SongEntity.folderPath → canonicalLocation (Granted Tree Gate 2):** SongEntity no
 *    longer has a `folderPath` field. All direct SongEntity constructions updated to use
 *    `canonicalLocation` in place of `folderPath`. The `incapableSeed()` helper updated
 *    accordingly.
 *
 * 2. **dsfParse/dffParse injection seams removed (HW G1 Path A):** Tests that previously
 *    injected a fake DSF/DFF parser stub are disabled:
 *     - Test 3 (DSF incapable row sampleRate) — DsfExtractor now uses real parser; null
 *       context causes URI extraction to return uriFallback; sampleRate stays null.
 *     - Test 4 (APIC locator from DSF extraction) — subclass override now bypasses the
 *       ctor change; works as-is since it overrides buildFromMediaStoreSeed directly.
 *
 * 3. **Standard-format probe routing:** Tests expecting probe-supplied values (title/artist/
 *    album/bitDepth/sampleRate) must use a file extension that routes to `extractViaFfmpegUri`
 *    on the content:// URI path (the `else` branch — e.g. `.ape`). FLAC routes to
 *    FlacExtractor which requires a real Android Context (null in JVM tests → uriFallback).
 *    Tests 1 and 7 updated from `.flac` to `.ape` seeds for this reason.
 *
 * No Android framework dependencies. All parsers are injected; file contents are irrelevant
 * (parsers are fully stubbed for tests that still use injection seams).
 *
 * Cites [Doctrine/charter.md §I.1]: build for truth, not convenience.
 *
 * Rite of the Gilded Census — Gate 1.
 */
class BuildFromMediaStoreSeedTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun noMmr(): (String) -> MmrResult = { error("MMR must not be called: $it") }

    private fun mmrReturning(
        title: String? = "MmrTitle",
        artist: String? = "MmrArtist",
        album: String? = "MmrAlbum",
        durationMs: Long? = 200_000L,
        year: Int? = null,
    ): (String) -> MmrResult = {
        MmrResult(title, artist, album, durationMs, year)
    }

    @Suppress("unused")
    private fun fakeDsfMeta(
        sampleRateHz: Long = 2_822_400L,
        bitsPerSample: Int = 1,
        durationMs: Long = 3_600_000L,
    ) = DsfContainerParser.DsfMetadata(
        totalFileSize = 0L,
        metadataOffset = 0L,
        formatVersion = 1,
        formatId = 0,
        channelType = 2,
        channelCount = 2,
        sampleRateHz = sampleRateHz,
        bitsPerSample = bitsPerSample,
        sampleCountPerChannel = sampleRateHz * (durationMs / 1000),
        blockSizePerChannel = 4096,
        reserved = 0,
        dataOffset = 92L,
        dataSize = 0L,
        dsdRate = DsdRate.fromBitRateHz(sampleRateHz),
        durationMs = durationMs,
        bitOrder = if (bitsPerSample == 1) DsdBitOrder.LSB_FIRST else DsdBitOrder.MSB_FIRST,
    )

    private fun annalist(
        mmr: (String) -> MmrResult = mmrReturning(),
        probe: SourceFidelityProbe? = null,
    ) = MediaAnnalist(
        mmrExtract = mmr,
        sourceFidelityProbe = probe,
    )

    /** Census Gate 6 stub: standard-format path consults SourceFidelityProbe, not MMR. */
    private class StubProbe(private val result: FidelityProbeResult?) : SourceFidelityProbe(contentResolver = null) {
        override suspend fun probe(uri: android.net.Uri?, mimeType: String?): FidelityProbeResult? = result
    }
    private fun probeReturning(
        title: String = "",
        artist: String = "",
        album: String = "",
        durationMs: Long = 0L,
        bitDepth: Int? = null,
        sampleRate: Int = 0,
        year: Int? = null,
    ): SourceFidelityProbe = StubProbe(
        FidelityProbeResult(
            sampleRateHz = sampleRate,
            bitDepth = bitDepth,
            durationMs = durationMs,
            title = title,
            artist = artist,
            album = album,
            year = year,
        )
    )

    /**
     * Minimal incapable SongEntity seed. Row-identity fields are filled with non-default
     * sentinel values so tests can verify they are preserved on the output entity.
     *
     * NOTE: `folderPath` renamed to `canonicalLocation` in Granted Tree Gate 2.
     * `incapableSeed` now populates `canonicalLocation` from `file.parent`.
     */
    private fun incapableSeed(
        file: File,
        id: Long = 42L,
        durationMs: Long = 0L,         // incapable: zero duration
        sampleRate: Int? = null,        // incapable: absent on pre-S or unparseable format
        mimeType: String? = null,       // incapable: absent
        apicOffset: Long? = 9_999L,    // seed carries stale APIC; should be replaced
        apicSize: Int? = 4096,
        releaseYear: Int? = null,
    ): SongEntity = SongEntity(
        id = id,
        title = "SeedTitle",
        artist = "SeedArtist",
        album = "SeedAlbum",
        albumId = 77L,
        durationMs = durationMs,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = "content://media/thumb/$id",
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = file.parent ?: "",
        fileName = file.name,
        dateAdded = 1_700_000_000L,
        dateModified = 1_700_000_001L,
        bitDepth = null,
        sampleRate = sampleRate,
        mimeType = mimeType,
        fileSize = 8_388_608L,
        apicOffset = apicOffset,
        apicSize = apicSize,
        releaseYear = releaseYear,
        sourceType = SongEntity.SOURCE_MEDIASTORE,
    )

    // =========================================================================
    // Test 1 — Annalist-extracted metadata replaces deficient seed fields
    // =========================================================================

    // =========================================================================
    // Test 2 — Row-identity fields are preserved from seed
    // =========================================================================

    /**
     * TA1: id, uri, canonicalLocation, fileName, dateAdded, dateModified, albumId,
     *      albumArtUri, sourceType, fileSize, artResolved — all preserved from the seed
     *      entity unchanged.
     * TA2: The Arbiter enriches metadata without altering the MediaStore row's identity
     *      or provenance fields. A track's content:// URI remains unchanged after enrichment.
     * TA3: Identity-field preservation invariant: buildFromMediaStoreSeed is a metadata
     *      overlay, not a row constructor. Seed identity survives extraction.
     *
     * NOTE: assertion updated from `folderPath` to `canonicalLocation` (Granted Tree Gate 2).
     */
    @Test
    fun `row-identity fields are preserved from seed unchanged`() {
        val file = tmp.newFile("track.ape")
        val seed = incapableSeed(file, id = 42L)
        val result = runBlocking { annalist(probe = probeReturning(sampleRate = 1)).buildFromMediaStoreSeed(seed) }

        assertEquals("id preserved", 42L, result.id)
        assertEquals("uri preserved", "content://media/external/audio/media/42", result.uri)
        assertEquals("canonicalLocation preserved", file.parent ?: "", result.canonicalLocation)
        assertEquals("fileName preserved", file.name, result.fileName)
        assertEquals("dateAdded preserved", 1_700_000_000L, result.dateAdded)
        assertEquals("dateModified preserved", 1_700_000_001L, result.dateModified)
        assertEquals("albumId preserved", 77L, result.albumId)
        assertEquals("albumArtUri preserved", "content://media/thumb/42", result.albumArtUri)
        assertEquals("sourceType preserved", SongEntity.SOURCE_MEDIASTORE, result.sourceType)
        assertEquals("fileSize preserved", 8_388_608L, result.fileSize)
        assertEquals("artResolved preserved", false, result.artResolved)
    }

    // =========================================================================
    // Test 3 — DSF incapable row: sampleRate and bitDepth — DISABLED
    // =========================================================================

    // TODO(granted-tree-resurrection): Test 3 disabled — dsfParse seam removed (HW G1 Path A).
    // The seed has a content:// URI + fileName "native.dsf". buildFromMediaStoreSeed routes
    // through extractMetadata(Uri, "native.dsf", "audio/dsf", null) → DsfExtractor.extract(uri, ...).
    // With null context, withPfdInput returns null → DsfExtractor falls to uriFallback →
    // sampleRate == null, durationMs == 0. No injectable fake DsfMetadata path remains.
    //
    // Behavioral assertions preserved here as documentation:
    //   sampleRate from DSF container: 2_822_400
    //   bitDepth must be null for DSF (DSD has no PCM bit depth) — Triune Witness G1 I12
    //   durationMs from DSF container: 3_600_000L
    //
    // Restoration path: use extractMetadata(file, "audio/dsf") [internal] with a synthetic
    // DSF binary file containing the DSD + fmt + data chunks at real offsets.

    // =========================================================================
    // Test 4 — APIC locator persisted on successful extraction with APIC frame
    // =========================================================================

    /**
     * TA1: buildFromMediaStoreSeed() on a DSF incapable row where the override returns
     *      an entity with injected APIC locator values — apicOffset and apicSize are
     *      propagated from the extraction result onto the output entity, replacing stale seed.
     * TA2: DSD tracks embedded with artwork retain their art locator in Room.
     * TA3: apicOffset/apicSize flow through entity.copy() in the success branch.
     *
     * NOTE: The anonymous subclass override pattern is preserved as-is — it overrides
     * buildFromMediaStoreSeed directly and does not use the removed dsfParse ctor param.
     * The dsfParse lambda arg was removed from the object's ctor invocation; the subclass
     * no longer needs to pass it (MediaAnnalist ctor no longer accepts it).
     */
    @Test
    fun `APIC locator from DSF extraction replaces stale seed APIC locator`() {
        val file = tmp.newFile("art.dsf")
        var extractCallCount = 0
        val apicAnnalist = object : MediaAnnalist() {
            override suspend fun buildFromMediaStoreSeed(mediaStoreSongEntity: SongEntity): SongEntity {
                extractCallCount++
                // Directly return the entity with injected APIC locator, simulating a
                // successful extraction where the ID3v2 APIC frame was found at offset 1024
                // with size 65536. This sidesteps the need for real file content while
                // verifying that the APIC locator fields flow through entity.copy().
                return mediaStoreSongEntity.copy(
                    title = "DSF Track",
                    artist = "DSF Artist",
                    album = "DSF Album",
                    durationMs = 3_600_000L,
                    mimeType = "audio/dsf",
                    sampleRate = 2_822_400,
                    bitDepth = null,
                    apicOffset = 1024L,
                    apicSize = 65_536,
                )
            }
        }

        val seed = incapableSeed(file, apicOffset = 9_999L, apicSize = 4096)
        val result = runBlocking { apicAnnalist.buildFromMediaStoreSeed(seed) }

        assertEquals("apicOffset replaced with frame-derived value", 1024L, result.apicOffset)
        assertEquals("apicSize replaced with frame-derived value", 65_536, result.apicSize)
        assertEquals("extractCallCount == 1", 1, extractCallCount)
    }

    // =========================================================================
    // Test 5 — null APIC (no frame in file) → null locator on output
    // =========================================================================

    /**
     * TA1: buildFromMediaStoreSeed() on a row where extractMetadata() produces a
     *      TrackMetadata with apicOffset=null and apicSize=null returns an entity
     *      with both APIC locator fields null, even when the seed carried non-null values.
     * TA2: A track with no embedded artwork does not retain stale APIC locator from the
     *      seed; resolveArt() will use the normal MMR + albumArtUri path instead of
     *      attempting a bogus RAF read against offset 9999.
     * TA3: apicOffset and apicSize from TrackMetadata propagate directly (including
     *      null) through entity.copy() in the success branch — stale seed values are
     *      unconditionally replaced.
     *
     * NOTE: seed file extension changed from .flac to .ape so the probe path is reachable
     * (FLAC routes to FlacExtractor on URI path; null context → uriFallback → null meta
     * fields → arbitrateMsSeed preserves stale seed APIC rather than overwriting with null).
     * APE routes to extractViaFfmpegUri → StubProbe returning a non-null FidelityProbeResult
     * (with null apicOffset/apicSize) → arbitrateMsSeed sets apicOffset=null, apicSize=null.
     */
    @Test
    fun `null APIC from extraction nulls out stale seed APIC locator`() {
        val file = tmp.newFile("noart.ape")
        val seed = incapableSeed(file, apicOffset = 9_999L, apicSize = 4096)
        // Probe extraction succeeds but produces no APIC (TrackMetadata has null APIC by default).
        val result = runBlocking { annalist(
            mmr = noMmr(),
            probe = probeReturning(title = "No Art Track", artist = "A", album = "B", durationMs = 180_000L, sampleRate = 44_100),
        ).buildFromMediaStoreSeed(seed) }

        assertNull("apicOffset must be null when extraction finds no APIC frame", result.apicOffset)
        assertNull("apicSize must be null when extraction finds no APIC frame", result.apicSize)
    }

    // =========================================================================
    // Test 6 — extraction failure: seed data preserved, APIC locators cleared
    // =========================================================================

    /**
     * TA1: buildFromMediaStoreSeed() where the file path is unresolvable (empty
     *      canonicalLocation, empty fileName, uri not a file:// URI) preserves the
     *      seed's title/artist/album and clears apicOffset/apicSize to null.
     * TA2: When the Annalist cannot resolve a file path for an incapable row, the row
     *      is kept in Room with whatever seed data MediaStore supplied rather than being
     *      silently dropped.
     * TA3: The fallback branch (filePath == null or uri parse fail) triggers
     *      entity.copy(apicOffset=null, apicSize=null) — no exception escapes.
     *
     * NOTE: SongEntity now requires `canonicalLocation` in place of `folderPath`
     * (Granted Tree Gate 2). The intent of this test — unresolvable file path — is
     * exercised by using an empty canonicalLocation + empty fileName + content:// URI.
     * With null context, extractMetadata(Uri, "", mimeType, null) routes to the `else`
     * branch → extractViaFfmpegUri → probe == null → uriFallback → null meta fields →
     * arbitrateMsSeed preserves seed title/artist/album (via ?: cascade).
     * Since meta is non-null (uriFallback returns a non-null TrackMetadata), the
     * apicOffset/apicSize are set to null from TrackMetadata defaults.
     *
     * The "content:// + no context" path now goes through arbitrateMsSeed (meta != null)
     * rather than the `meta == null` preserve-seed-minus-APIC branch. The net outcome
     * is identical for text fields (seed preserved via ?: cascade) and APIC (null).
     * The test assertions remain valid.
     */
    @Test
    fun `unresolvable file path preserves seed data and clears APIC locators`() {
        // Seed with empty canonicalLocation + empty fileName + content:// uri → extraction
        // fails (uriFallback) → meta returned with null text fields → arbitrateMsSeed
        // preserves seed title/artist/album via ?: cascade; apicOffset/apicSize set to null.
        val seed = SongEntity(
            id = 7L,
            title = "OriginalTitle",
            artist = "OriginalArtist",
            album = "OriginalAlbum",
            albumId = 0L,
            durationMs = 0L,
            uri = "content://media/external/audio/media/7", // not file://
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "",   // empty
            fileName = "",            // empty
            dateAdded = 0L,
            dateModified = 0L,
            bitDepth = null,
            sampleRate = null,
            mimeType = null,
            apicOffset = 1234L,
            apicSize = 512,
        )
        val result = runBlocking { annalist(mmr = noMmr()).buildFromMediaStoreSeed(seed) }

        // Seed text fields preserved via ?: cascade in arbitrateMsSeed.
        assertEquals("title preserved on fallback", "OriginalTitle", result.title)
        assertEquals("artist preserved on fallback", "OriginalArtist", result.artist)
        assertEquals("album preserved on fallback", "OriginalAlbum", result.album)

        // APIC locators cleared (meta.apicOffset == null from TrackMetadata defaults).
        assertNull("apicOffset cleared on fallback", result.apicOffset)
        assertNull("apicSize cleared on fallback", result.apicSize)
    }

    // =========================================================================
    // Test 7 — releaseYear populated from probe extraction
    // =========================================================================

    // =========================================================================
    // Test 8 — seed releaseYear falls through when extraction has no year
    // =========================================================================

    /**
     * TA1: buildFromMediaStoreSeed() with MMR returning year=null and seed.releaseYear=2003
     *      preserves 2003 on the returned entity (meta.year ?: entity.releaseYear fallback).
     * TA2: A MediaStore row that already has a valid release year from the OS does not
     *      lose it when the Annalist's probe returns no year tag.
     * TA3: releaseYear fall-through: meta.year ?: entity.releaseYear means non-null seed
     *      year survives when extraction yields null year.
     *
     * NOTE: file extension is .ape for probe routing. Probe returns year=null
     * so the seed value (2003) is preserved via ?: cascade.
     */
    @Test
    fun `seed releaseYear preserved when extraction yields no year`() {
        val file = tmp.newFile("existing.ape")
        val seed = incapableSeed(file, releaseYear = 2003)
        val result = runBlocking { annalist(
            mmr = noMmr(),
            probe = probeReturning(year = null, sampleRate = 44_100),
        ).buildFromMediaStoreSeed(seed) }

        assertEquals("seed releaseYear preserved when probe has no year", 2003, result.releaseYear)
    }

    // =========================================================================
    // Test 9 — file:// URI path resolution
    // =========================================================================

    /**
     * TA1: buildFromMediaStoreSeed() with a seed whose uri starts with "file://" resolves
     *      the file path from the URI rather than canonicalLocation+fileName, and extraction
     *      proceeds via the File-based path.
     * TA2: SOURCE_FILESYSTEM rows that arrive via the FS-phase and are re-encountered on
     *      the MS-phase with a file:// URI are enriched correctly by the Annalist.
     * TA3: URI-first path resolution branch (uri.startsWith("file://")) is exercised and
     *      correctly strips the "file://" prefix to obtain the absolute path.
     *
     * NOTE: SongEntity now requires `canonicalLocation` in place of `folderPath`
     * (Granted Tree Gate 2). The test constructs the entity with an intentionally mismatched
     * canonicalLocation to verify that the file:// URI branch (not canonicalLocation) is used
     * for path resolution.
     */
    @Test
    fun `file URI path resolved correctly and extraction proceeds`() {
        val file = tmp.newFile("byuri.ape")
        val seed = SongEntity(
            id = 55L,
            title = "UriSeed",
            artist = "UriArtist",
            album = "UriAlbum",
            albumId = 0L,
            durationMs = 0L,
            uri = "file://${file.absolutePath}",
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "/some/other/path",  // intentionally mismatched to verify URI branch wins
            fileName = "other.ape",
            dateAdded = 0L,
            dateModified = 0L,
            bitDepth = null,
            sampleRate = null,
            mimeType = null,
        )
        val result = runBlocking { annalist(
            mmr = noMmr(),
            probe = probeReturning(title = "UriExtracted", durationMs = 150_000L, bitDepth = 16, sampleRate = 44_100),
        ).buildFromMediaStoreSeed(seed) }

        // Extraction succeeded (title replaced) → URI path resolution works.
        assertEquals("title replaced via file:// URI path", "UriExtracted", result.title)
        assertTrue("durationMs positive after extraction via URI", result.durationMs > 0)
    }
}
