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

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.ApicLocator
import com.voxmachinaaudio.player.data.db.ArtUpdate
import com.voxmachinaaudio.player.data.db.FallbackCandidateRow
import com.voxmachinaaudio.player.data.db.ScanDirCacheEntity
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.SongListRow
import com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM unit tests for [AlbumFidelityClassifier] — Rite of the Witnessed Shelf, Gate 1.
 *
 * Covers the per-track truth table (`classifyTrack`, reached via [MusicRepository.albums]
 * since the classifier's own `classifyTrack` is file-private), the `aggregate` majority/
 * tie/chevron rules (I2 — tie never overstates), and facet-parity across the Artists vs
 * Album-Artists browse facets (I3 — fidelity derives from `tracks`, never `artistSelector`).
 *
 * Pure JVM — no Compose runtime, no Android framework.
 * Citation: `memory/proposed/campaign_rite_of_the_witnessed_shelf.md` §Gate 1 Tests (rev1.2).
 */
class AlbumFidelityClassifierTest {

    private val repo: MusicRepository by lazy {
        val f = createTempFile("witnessed_shelf_test", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = LibrarySyncManager(
            ctx = null,
            songDao = StubSongDao(),
            upgradeStateStore = LibraryUpgradeStateStore(
                PreferenceDataStoreFactory.create(produceFile = { f })
            ),
        )
        MusicRepository(syncMgr)
    }

    // ── Fixture builder ───────────────────────────────────────────────────────────

    private fun song(
        id: Long,
        bitDepth: Int? = null,
        sampleRate: Int? = null,
        isDsd: Boolean = false,
        mimeType: String? = null,
        album: String = "Album",
        albumId: Long = 1L,
        artist: String = "Artist",
        albumArtist: String? = null,
    ) = Song(
        id = id,
        title = "Track $id",
        artist = artist,
        album = album,
        albumId = albumId,
        durationMs = 200_000L,
        uri = "content://media/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        mimeType = mimeType,
        isDsd = isDsd,
        albumArtist = albumArtist,
    )

    /** Single-track album helper — isolates one [AlbumFidelityClassifier.aggregate] call. */
    private fun aggregateOne(track: Song): AlbumFidelity? =
        repo.albums(listOf(track)).single().fidelity

    // ── classifyTrack truth table (via aggregate over a single-track album) ──────

    @Test
    fun `standard lossless boundary 16-44_1`() {
        val fidelity = aggregateOne(song(id = 1L, bitDepth = 16, sampleRate = 44_100))
        assertEquals(FidelityTier.STANDARD_LOSSLESS, fidelity?.tier)
        assertEquals(FidelityValue.Lossless(16, 44_100), fidelity?.value)
    }

    @Test
    fun `standard lossless boundary 24-48`() {
        val fidelity = aggregateOne(song(id = 1L, bitDepth = 24, sampleRate = 48_000))
        assertEquals(FidelityTier.STANDARD_LOSSLESS, fidelity?.tier)
        assertEquals(FidelityValue.Lossless(24, 48_000), fidelity?.value)
    }

    @Test
    fun `standard lossless boundary 24-44_1`() {
        val fidelity = aggregateOne(song(id = 1L, bitDepth = 24, sampleRate = 44_100))
        assertEquals(FidelityTier.STANDARD_LOSSLESS, fidelity?.tier)
    }

    @Test
    fun `standard lossless boundary 16-48`() {
        val fidelity = aggregateOne(song(id = 1L, bitDepth = 16, sampleRate = 48_000))
        assertEquals(FidelityTier.STANDARD_LOSSLESS, fidelity?.tier)
    }

    @Test
    fun `hi-res boundary 16-96`() {
        val fidelity = aggregateOne(song(id = 1L, bitDepth = 16, sampleRate = 96_000))
        assertEquals(FidelityTier.HIRES_OR_DSD, fidelity?.tier)
        assertEquals(FidelityValue.Lossless(16, 96_000), fidelity?.value)
    }

    @Test
    fun `hi-res boundary 24-96`() {
        val fidelity = aggregateOne(song(id = 1L, bitDepth = 24, sampleRate = 96_000))
        assertEquals(FidelityTier.HIRES_OR_DSD, fidelity?.tier)
    }

    @Test
    fun `hi-res boundary 32-48`() {
        val fidelity = aggregateOne(song(id = 1L, bitDepth = 32, sampleRate = 48_000))
        assertEquals(FidelityTier.HIRES_OR_DSD, fidelity?.tier)
    }

    @Test
    fun `hi-res boundary 24-192`() {
        val fidelity = aggregateOne(song(id = 1L, bitDepth = 24, sampleRate = 192_000))
        assertEquals(FidelityTier.HIRES_OR_DSD, fidelity?.tier)
    }

    @Test
    fun `lossy track classifies via mimeType with LOSSY tier`() {
        val fidelity = aggregateOne(
            song(id = 1L, bitDepth = null, sampleRate = 44_100, mimeType = "audio/mp4")
        )
        assertEquals(FidelityTier.LOSSY, fidelity?.tier)
        assertEquals(FidelityValue.Lossy("audio/mp4"), fidelity?.value)
    }

    @Test
    fun `null-bitDepth null-mime track is unwitnessed, not fabricated LOSSY (G1-U4)`() {
        // Rite of the Single Tongue — G1/U4: null bitDepth used to fabricate LOSSY
        // unconditionally. Now classifyMime(null, isDsd=false) -> UNKNOWN (the `else`
        // branch of the MIME table) -> unwitnessed (null), never fabricated.
        val fidelity = aggregateOne(song(id = 1L, bitDepth = null, sampleRate = 44_100, mimeType = null))
        assertNull(fidelity)
    }

    // ── G1-U4 four-class map (null-bitDepth branch only) ─────────────────────────
    // classifyMime(mime, isDsd) -> LOSSY keeps the LOSSY stamp; LOSSLESS/UNCOMPRESSED/
    // UNKNOWN -> null (unwitnessed). See AlbumFidelityClassifier.classifyTrack KDoc.

    @Test
    fun `G1-U4 null-bitDepth LOSSY mime keeps the LOSSY stamp`() {
        val fidelity = aggregateOne(song(id = 1L, bitDepth = null, sampleRate = 44_100, mimeType = "audio/mpeg"))
        assertEquals(FidelityTier.LOSSY, fidelity?.tier)
        assertEquals(FidelityValue.Lossy("audio/mpeg"), fidelity?.value)
    }

    @Test
    fun `G1-U4 null-bitDepth LOSSLESS mime is unwitnessed, not fabricated`() {
        // audio/flac classifies LOSSLESS via classifyMime; a null bitDepth on a
        // LOSSLESS-shaped MIME must be unwitnessed, never fabricated LOSSY.
        val fidelity = aggregateOne(song(id = 1L, bitDepth = null, sampleRate = 44_100, mimeType = "audio/flac"))
        assertNull(fidelity)
    }

    @Test
    fun `G1-U4 null-bitDepth UNCOMPRESSED mime is unwitnessed, not fabricated`() {
        val fidelity = aggregateOne(song(id = 1L, bitDepth = null, sampleRate = 44_100, mimeType = "audio/wav"))
        assertNull(fidelity)
    }

    @Test
    fun `G1-U4 null-bitDepth UNKNOWN mime is unwitnessed`() {
        val fidelity = aggregateOne(
            song(id = 1L, bitDepth = null, sampleRate = 44_100, mimeType = "audio/x-matroska")
        )
        assertNull(fidelity)
    }

    @Test
    fun `G1-U4 declared residual - null-bitDepth audio-mp4 MIME stamps LOSSY even for true ALAC content`() {
        // audio/mp4 / audio/mp4a-latm classify LOSSY via MIME-only (modal AAC per Regent
        // ruling 2026-05-08) — MIME-only classification cannot see the codec=alac
        // disambiguation that FFmpeg codec-priority resolves elsewhere (BitPerfectScanner /
        // SourceMetadataFactory Path 2D). Declared residual: an actually-lossless
        // ALAC-in-.m4a file with a null witnessed bitDepth is classified LOSSY here (not
        // fabricated, not unwitnessed) — the plain MIME-only verdict, which happens to
        // undercount this one cohort rather than overstate it.
        val fidelity = aggregateOne(song(id = 1L, bitDepth = null, sampleRate = 44_100, mimeType = "audio/mp4"))
        assertEquals(FidelityTier.LOSSY, fidelity?.tier)
    }

    @Test
    fun `G1-U4 lossy MIME casing normalizes to one equal FidelityValue (P1 fixup)`() {
        // Rite of the Cloven Shelf — Gate 1 Veritas close P1: FidelityValue.Lossy used to
        // key on the RAW witnessed mimeType, so ingest casing noise ("audio/mpeg" vs
        // "Audio/MPEG") produced two UNEQUAL Lossy values for what is semantically the
        // same lossy MIME — an equality-bearing quality key split on casing noise, not a
        // real difference. classifyTrack now normalizes before constructing Lossy.
        val lower = aggregateOne(song(id = 1L, bitDepth = null, sampleRate = 44_100, mimeType = "audio/mpeg"))
        val mixedCase = aggregateOne(song(id = 1L, bitDepth = null, sampleRate = 44_100, mimeType = "Audio/MPEG"))
        assertEquals(lower?.value, mixedCase?.value)
        assertEquals(FidelityValue.Lossy("audio/mpeg"), lower?.value)
        assertEquals(FidelityValue.Lossy("audio/mpeg"), mixedCase?.value)
    }

    @Test
    fun `dsd track classifies HIRES_OR_DSD with witnessed rate`() {
        val fidelity = aggregateOne(song(id = 1L, isDsd = true, sampleRate = 2_822_400))
        assertEquals(FidelityTier.HIRES_OR_DSD, fidelity?.tier)
        assertEquals(FidelityValue.Dsd(2_822_400), fidelity?.value)
    }

    @Test
    fun `unwitnessed non-dsd track with null sample rate yields null album fidelity`() {
        val fidelity = aggregateOne(song(id = 1L, bitDepth = null, sampleRate = null))
        assertNull(fidelity)
    }

    @Test
    fun `unwitnessed dsd track with null sample rate yields null album fidelity`() {
        val fidelity = aggregateOne(song(id = 1L, isDsd = true, sampleRate = null))
        assertNull(fidelity)
    }

    // ── aggregate: majority + chevron rules ───────────────────────────────────────

    @Test
    fun `uniform tier yields NONE chevron`() {
        val tracks = (1..4).map { song(id = it.toLong(), bitDepth = 16, sampleRate = 44_100) }
        val fidelity = repo.albums(tracks).single().fidelity
        assertEquals(FidelityTier.STANDARD_LOSSLESS, fidelity?.tier)
        assertEquals(FidelityChevron.NONE, fidelity?.chevron)
    }

    @Test
    fun `one lower-tier outlier yields DOWN chevron on the majority stamp`() {
        val majority = (1..4).map { song(id = it.toLong(), bitDepth = 16, sampleRate = 44_100) }
        val outlier = song(id = 5L, bitDepth = null, sampleRate = 44_100, mimeType = "audio/mp4")
        val fidelity = repo.albums(majority + outlier).single().fidelity
        assertEquals(FidelityTier.STANDARD_LOSSLESS, fidelity?.tier)
        assertEquals(FidelityChevron.DOWN, fidelity?.chevron)
    }

    @Test
    fun `one higher-tier outlier yields UP chevron on the majority stamp`() {
        val majority = (1..4).map { song(id = it.toLong(), bitDepth = 16, sampleRate = 44_100) }
        val outlier = song(id = 5L, bitDepth = 24, sampleRate = 96_000)
        val fidelity = repo.albums(majority + outlier).single().fidelity
        assertEquals(FidelityTier.STANDARD_LOSSLESS, fidelity?.tier)
        assertEquals(FidelityChevron.UP, fidelity?.chevron)
    }

    @Test
    fun `outliers in both directions yield BOTH chevron`() {
        val majority = (1..4).map { song(id = it.toLong(), bitDepth = 16, sampleRate = 44_100) }
        val lowerOutlier = song(id = 5L, bitDepth = null, sampleRate = 44_100, mimeType = "audio/mp4")
        val higherOutlier = song(id = 6L, bitDepth = 24, sampleRate = 96_000)
        val fidelity = repo.albums(majority + lowerOutlier + higherOutlier).single().fidelity
        assertEquals(FidelityTier.STANDARD_LOSSLESS, fidelity?.tier)
        assertEquals(FidelityChevron.BOTH, fidelity?.chevron)
    }

    // ── aggregate: tie rule (I2 — never overstate) ────────────────────────────────

    @Test
    fun `true tie between two tiers shows the floor tier value with UP chevron, never the higher value`() {
        val hiRes = (1..6).map { song(id = it.toLong(), bitDepth = 24, sampleRate = 96_000) }
        val cd = (7..12).map { song(id = it.toLong(), bitDepth = 16, sampleRate = 44_100) }
        val fidelity = repo.albums(hiRes + cd).single().fidelity
        assertEquals(FidelityTier.STANDARD_LOSSLESS, fidelity?.tier)
        assertEquals(FidelityValue.Lossless(16, 44_100), fidelity?.value)
        assertEquals(FidelityChevron.UP, fidelity?.chevron)
        // I2 counterexample: the tie NEVER shows the higher (hi-res) value.
        assertNotEquals(FidelityValue.Lossless(24, 96_000), fidelity?.value)
    }

    @Test
    fun `three-way tie shows the lowest present tier as floor with UP chevron`() {
        val lossy = (1..2).map {
            song(id = it.toLong(), bitDepth = null, sampleRate = 44_100, mimeType = "audio/mp4")
        }
        val standard = (3..4).map { song(id = it.toLong(), bitDepth = 16, sampleRate = 44_100) }
        val hiRes = (5..6).map { song(id = it.toLong(), bitDepth = 24, sampleRate = 96_000) }
        val fidelity = repo.albums(lossy + standard + hiRes).single().fidelity
        assertEquals(FidelityTier.LOSSY, fidelity?.tier)
        assertEquals(FidelityChevron.UP, fidelity?.chevron)
    }

    @Test
    fun `internal value tie within a tier breaks to the lower value`() {
        // Two distinct STANDARD_LOSSLESS values tied 2-2 within the same (majority) tier.
        val lower = (1..2).map { song(id = it.toLong(), bitDepth = 16, sampleRate = 44_100) }
        val higher = (3..4).map { song(id = it.toLong(), bitDepth = 24, sampleRate = 48_000) }
        val fidelity = repo.albums(lower + higher).single().fidelity
        assertEquals(FidelityTier.STANDARD_LOSSLESS, fidelity?.tier)
        assertEquals(FidelityValue.Lossless(16, 44_100), fidelity?.value)
        assertEquals(FidelityChevron.NONE, fidelity?.chevron)
    }

    // ── aggregate: unwitnessed handling ───────────────────────────────────────────

    @Test
    fun `all-unwitnessed album yields null fidelity`() {
        val tracks = (1..3).map { song(id = it.toLong(), bitDepth = null, sampleRate = null) }
        val fidelity = repo.albums(tracks).single().fidelity
        assertNull(fidelity)
    }

    @Test
    fun `some-unwitnessed tracks are excluded from derivation`() {
        val witnessed = (1..4).map { song(id = it.toLong(), bitDepth = 16, sampleRate = 44_100) }
        val unwitnessed = song(id = 5L, bitDepth = null, sampleRate = null)
        val fidelity = repo.albums(witnessed + unwitnessed).single().fidelity
        assertEquals(FidelityTier.STANDARD_LOSSLESS, fidelity?.tier)
        assertEquals(FidelityChevron.NONE, fidelity?.chevron)
    }

    // ── Facet-parity (I3): Artists facet vs Album-Artists facet ──────────────────

    @Test
    fun `identical album fidelity via Artists facet and Album-Artists facet`() {
        val tracks = listOf(
            song(id = 1L, bitDepth = 16, sampleRate = 44_100, artist = "2Pac", albumArtist = "2Pac"),
            song(id = 2L, bitDepth = 16, sampleRate = 44_100, artist = "2Pac", albumArtist = "2Pac"),
            song(id = 3L, bitDepth = 24, sampleRate = 96_000, artist = "2Pac", albumArtist = "2Pac"),
        )

        val viaArtists = repo.albumsByArtist(tracks, "2Pac").single().fidelity
        val viaAlbumArtists = repo.albumsByAlbumArtist(tracks, "2Pac").single().fidelity

        assertEquals(viaArtists, viaAlbumArtists)
        assertEquals(FidelityTier.STANDARD_LOSSLESS, viaArtists?.tier)
        assertEquals(FidelityChevron.UP, viaArtists?.chevron)
    }

    // ── trackFidelity (Gate 3 — The Track Witness, rev1.3) ───────────────────────

    @Test
    fun `trackFidelity classifies a lossless track with NONE chevron`() {
        val fidelity = AlbumFidelityClassifier.trackFidelity(song(id = 1L, bitDepth = 24, sampleRate = 96_000))
        assertEquals(FidelityTier.HIRES_OR_DSD, fidelity?.tier)
        assertEquals(FidelityValue.Lossless(24, 96_000), fidelity?.value)
        assertEquals(FidelityChevron.NONE, fidelity?.chevron)
    }

    @Test
    fun `trackFidelity classifies a standard-lossless track with NONE chevron`() {
        val fidelity = AlbumFidelityClassifier.trackFidelity(song(id = 1L, bitDepth = 16, sampleRate = 44_100))
        assertEquals(FidelityTier.STANDARD_LOSSLESS, fidelity?.tier)
        assertEquals(FidelityValue.Lossless(16, 44_100), fidelity?.value)
        assertEquals(FidelityChevron.NONE, fidelity?.chevron)
    }

    @Test
    fun `trackFidelity classifies a DSD track with NONE chevron`() {
        val fidelity = AlbumFidelityClassifier.trackFidelity(song(id = 1L, isDsd = true, sampleRate = 5_644_800))
        assertEquals(FidelityTier.HIRES_OR_DSD, fidelity?.tier)
        assertEquals(FidelityValue.Dsd(5_644_800), fidelity?.value)
        assertEquals(FidelityChevron.NONE, fidelity?.chevron)
    }

    @Test
    fun `trackFidelity classifies a lossy track with NONE chevron`() {
        val fidelity = AlbumFidelityClassifier.trackFidelity(
            song(id = 1L, bitDepth = null, sampleRate = 44_100, mimeType = "audio/mpeg")
        )
        assertEquals(FidelityTier.LOSSY, fidelity?.tier)
        assertEquals(FidelityValue.Lossy("audio/mpeg"), fidelity?.value)
        assertEquals(FidelityChevron.NONE, fidelity?.chevron)
    }

    @Test
    fun `trackFidelity null-bitDepth null-mime track is unwitnessed, not fabricated LOSSY (G1-U4)`() {
        // Rite of the Single Tongue — G1/U4: symmetric with the aggregate-path test above.
        val fidelity = AlbumFidelityClassifier.trackFidelity(
            song(id = 1L, bitDepth = null, sampleRate = 44_100, mimeType = null)
        )
        assertNull(fidelity)
    }

    @Test
    fun `trackFidelity returns null for an unwitnessed non-dsd track`() {
        val fidelity = AlbumFidelityClassifier.trackFidelity(song(id = 1L, bitDepth = null, sampleRate = null))
        assertNull(fidelity)
    }

    @Test
    fun `trackFidelity returns null for an unwitnessed dsd track`() {
        val fidelity = AlbumFidelityClassifier.trackFidelity(song(id = 1L, isDsd = true, sampleRate = null))
        assertNull(fidelity)
    }

    // ── Minimal stub ─────────────────────────────────────────────────────────────

    private class StubSongDao : SongDao {
    override suspend fun hasSplitOverride(songId: Long): Boolean = false
    override suspend fun insertSplitOverrideIfAbsent(songId: Long) {}
    override suspend fun hasPendingEnrichment(songId: Long): Boolean = false
    override suspend fun copyPendingEnrichment(oldId: Long, newId: Long) {}
    override suspend fun moveEnrichmentCandidates(oldId: Long, newId: Long) {}
    override suspend fun deletePendingEnrichment(songId: Long) {}
        override fun allSongs(): Flow<List<SongListRow>> = emptyFlow()
        override suspend fun availableSongsPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.SongDao.RootKeyedRow> = emptyList()
        override fun songsChangeTicker(): kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow()
        override fun allSongsForRediscovery(): Flow<List<SongEntity>> = emptyFlow()
        override suspend fun allIds(): List<Long> = emptyList()
        override suspend fun allMediaStoreIdsWithModified(): List<SongDao.IdModified> = emptyList()
        override suspend fun allMediaStoreCanonicalLocationAndFileNames(): List<SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalLocationAndFileNames(): List<SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalProjection(): List<SongDao.SafCanonicalProjection> = emptyList()
        override suspend fun allFilesystemDirKeys(): List<SongDao.IdDirKey> = emptyList()
    override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
    override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
        override suspend fun allFilesystemIdsAndDateAdded(): List<SongDao.IdDateAdded> = emptyList()
        override suspend fun upsert(songs: List<SongEntity>) = Unit
        override suspend fun deleteMediaStoreSongsByIds(ids: List<Long>) = Unit
        override suspend fun deleteMediaStoreById(id: Long): Int = 0
        override suspend fun deleteFilesystemByIds(ids: List<Long>) = Unit
        override suspend fun updateArt(id: Long, path: String?) = Unit
        override suspend fun nullifyAlbumArt(id: Long) = Unit
        override fun updateArtSync(id: Long, path: String?) = Unit
        override fun updateArtWithApicSync(id: Long, path: String?, apicOffset: Long?, apicSize: Int?) {}
        override fun updateArtBackSync(id: Long, path: String?) {}
        override fun updateArtWithApicBackSync(id: Long, path: String?, apicOffsetBack: Long?, apicSizeBack: Int?) {}
        override suspend fun versoCarrier(id: Long): com.voxmachinaaudio.player.data.db.VersoCarrier? = null
        override fun nullifyAlbumArtSync(id: Long) = Unit
        override fun batchUpdateArt(updates: List<ArtUpdate>) = Unit
        override suspend fun deleteAll() = Unit
        override suspend fun allScanDirCache(): List<ScanDirCacheEntity> = emptyList()
        override suspend fun allScanDirCacheKeys(): List<SongDao.DirCacheKey> = emptyList()
        override suspend fun upsertDirCache(entries: List<ScanDirCacheEntity>) = Unit
        override suspend fun deleteAllScanDirCache() = Unit
        override suspend fun deleteScanDirCacheByTreePrefix(treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String) = Unit
        override suspend fun apicLocatorsByIds(ids: List<Long>): List<ApicLocator> = emptyList()
        override suspend fun fallbackCandidates(): List<FallbackCandidateRow> = emptyList()
        override suspend fun zeroDateModifiedByIds(ids: List<Long>) = Unit
        override suspend fun unresolvedArtPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic> = emptyList()
        override suspend fun unresolvedArtCount(): Int = 0
        override suspend fun allIdsPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun identityRecomputeCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun scanDirCachePage(afterAuthority: String, afterDocId: String, limit: Int) = emptyList<Nothing>()
        override suspend fun scanDirCacheKeysPage(afterAuthority: String, afterDocId: String, limit: Int) = emptyList<Nothing>()
        override suspend fun albumArtUriToAlbumIdPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allFilesystemIdsAndDateAddedPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun fallbackCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun staleDsdDecimatorCandidatesPage(cutoffMs: Long, dsdMimeTypes: Collection<String>, dsdCompressionTypes: Collection<String>, afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allMediaStoreIdsWithModifiedPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allMediaStoreCanonicalLocationAndFileNamesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allFilesystemCanonicalLocationAndFileNamesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allFilesystemCanonicalProjectionPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allFilesystemDirKeysPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun resolvedArtForLivenessSweepPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun getSourceFilesystemRowsWithZeroAlbumIdPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun tagEnrichmentCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun backfillCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun staleTruePeakCandidatesPage(cutoffMs: Long, afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun lowBandUnmeasuredCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun loudnessAnchorScanRowsPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allSongsPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allSongsForRediscoveryPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun resolvedArtForLivenessSweep(): List<com.voxmachinaaudio.player.data.db.ArtLivenessCandidate> = emptyList()
        override suspend fun rearmArtForLivenessSweep(ids: List<Long>) {}
        override suspend fun canonicalLocationById(id: Long): String? = null
        override suspend fun findRowByCanonicalLocation(canonicalLocation: String, fileName: String): Long? = null
        override suspend fun findAnyRowHoldingCanonicalKey(canonicalLocation: String, fileName: String, excludeId: Long): SongDao.CanonicalKeyHolder? = null
        override suspend fun migrateFsRowToMediaStore(fsRowId: Long, msEntity: SongEntity) {}
        override suspend fun getSourceFilesystemRowsWithZeroAlbumId(): List<SongEntity> = emptyList()
        override suspend fun backfillFilesystemAlbumIds(rows: List<SongEntity>) = upsert(rows)
        override suspend fun deleteByTreeAuthority(treeAuthority: String) = Unit
        override suspend fun deleteScanDirCacheByTreeAuthority(treeAuthority: String) = Unit
        override suspend fun deleteByTreeAndPrefix(treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String) = Unit
        override suspend fun deletePlaylistRowsByMime(playlistMimes: Set<String>): Int = 0
        override suspend fun deletePlaylistRowsBySuffix(suffixPattern: String): Int = 0
        override suspend fun countAll(): Long = 0L
        override suspend fun countLossless(): Long = 0L
        override suspend fun losslessCensusRows(): List<com.voxmachinaaudio.player.data.db.SongDao.CodecCensusRow> = emptyList()
        override suspend fun countDsd(): Long = 0L
        override suspend fun findSongById(id: Long): SongEntity? = null
        override suspend fun chartaProvenance(id: Long): com.voxmachinaaudio.player.data.db.ChartaProvenance? = null
        override suspend fun findFirstSongByNormalizedAlbum(normalizedAlbumId: String): SongEntity? = null
        override suspend fun findFirstSongByNormalizedArtist(normalizedArtistId: String): SongEntity? = null
        override suspend fun findFirstSongByAlbumId(albumId: Long): SongEntity? = null
        override suspend fun albumArtUriToAlbumId(): List<com.voxmachinaaudio.player.data.db.AlbumArtUriAlbumIdRow> = emptyList()
        override suspend fun tagEnrichmentCandidates(): List<SongDao.TagEnrichmentCandidate> = emptyList()
        // Rite of the Kept Witness — G1.
        override fun updateCodecEnrichmentSync(songId: Long, codec: String?, lastEnrichedDateModified: Long) = Unit
        override fun updateTagEnrichmentSync(songId: Long, albumArtist: String?, genre: String?, composer: String?, compilation: Boolean?, bpm: Int?, initialKey: String?, albumMbid: String?, albumMedia: String?, albumVersion: String?, albumCatalogNumber: String?, albumBarcode: String?, recordLabel: String?, isrc: String?, releaseDate: String?, style: String?, country: String?, producer: String?, engineer: String?, mixer: String?, codec: String?, lastEnrichedDateModified: Long) = Unit
        override suspend fun identityRecomputeCandidates(): List<SongDao.IdentityRecomputeCandidate> = emptyList()
        override fun updateAlbumIdSync(songId: Long, albumId: Long) = Unit
        // Rite of the Unbidden Level — Gate 3.
        override suspend fun songIdsByAlbum(albumId: Long): List<Long> = emptyList()
        override suspend fun songIdsByNormalizedArtist(normalizedArtist: String): List<Long> = emptyList()
        override suspend fun songIdsByCanonicalLocation(canonicalLocation: String): List<Long> = emptyList()
        override suspend fun backfillCandidates(): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun staleTruePeakCandidates(cutoffMs: Long): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun staleDsdDecimatorCandidates(cutoffMs: Long, dsdMimeTypes: Collection<String>, dsdCompressionTypes: Collection<String>): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun lowBandUnmeasuredCandidates(): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun countLowBandUnmeasured(): Int = 0
        override suspend fun countLowBandReady(): Int = 0
        override suspend fun tempoUnmeasuredCandidatesPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun countTempoUnmeasured(): Int = 0
        override suspend fun countStaleTruePeak(cutoffMs: Long): Int = 0
        override suspend fun countStaleDsdDecimator(cutoffMs: Long, dsdMimeTypes: Collection<String>, dsdCompressionTypes: Collection<String>): Int = 0
        override suspend fun loudnessAnchorScanRows(): List<com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow> = emptyList()
        // Rite of the Album Charta — Gate A.
        override suspend fun albumChartaProvenance(albumId: Long): List<com.voxmachinaaudio.player.data.db.AlbumChartaProvenanceRow> = emptyList()
    }
}
