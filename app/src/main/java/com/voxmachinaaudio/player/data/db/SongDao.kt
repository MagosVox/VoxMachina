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

package com.voxmachinaaudio.player.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.data.FilesystemScanPolicy
import kotlinx.coroutines.flow.Flow

/**
 * APIC locator projection — songId + the two nullable offset/size columns.
 *
 * Used by the re-tag invalidation diff-step ([SongDao.upsertWithStaleArtDetection]) and
 * the sentinel pass. Callers MUST chunk to ≤ [FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS]
 * to avoid SQLite IN-clause overflow.
 */
data class ApicLocator(
    val songId: Long,
    val apicOffset: Long?,
    val apicSize: Int?,
)

/**
 * Narrow fallback-row projection for the schema-version sentinel pass.
 *
 * Contains only (id, fileName, title) — heap-bounded by niche-row count, not the full
 * library. [title] is nullable defensively: older rows may carry null
 * (though the canonical schema marks title NOT NULL, sentinel code treats null safely).
 */
/**
 * Narrow projection `(albumArtUri, albumId)` for historical Refrain recovery.
 * See [SongDao.albumArtUriToAlbumId]. `albumArtUri` is
 * non-null by the query's `LIKE 'content://…/albumart/%'` filter (declared nullable to
 * match the column type; the consumer treats a null/unparseable trailing osId as skip).
 */
data class AlbumArtUriAlbumIdRow(
    val albumArtUri: String?,
    val albumId: Long,
)

/** [AlbumArtUriAlbumIdRow] with its `songs.id`, the keyset of [SongDao.albumArtUriToAlbumIdPage]. */
data class AlbumArtUriAlbumIdPageRow(
    val id: Long,
    @androidx.room.Embedded val row: AlbumArtUriAlbumIdRow,
)

data class FallbackCandidateRow(
    val songId: Long,
    val fileName: String,
    val title: String?,
)

/**
 * Projection for the art-resolution pass — carries the APIC locator and enough
 * context for the resolver to choose the RAF path vs. the MMR path.
 *
 * Rows with non-null [apicOffset] use the RAF path — this includes SOURCE_FILESYSTEM
 * rows, arbitrated SOURCE_MEDIASTORE rows where MediaStore was incapable and
 * MediaAnnalist persisted the APIC locator at ingest time, AND capable
 * SOURCE_MEDIASTORE rows typed-resolved by
 * [com.voxmachinaaudio.player.data.LibrarySyncManager]'s resolveArt typed
 * complement on a prior cycle (offsets persist only on a positive typed find
 * + successful bake). All other rows use MMR (MediaMetadataRetriever).
 *
 * For content:// URI rows (arbitrated MS rows), [folderPath] and [fileName] allow
 * the RAF path to reconstruct the real file path when the URI cannot be stripped
 * to a file path directly.
 */
data class UnresolvedArtWithApic(
    val songId: Long,
    val uri: String,
    val sourceType: Int,
    val apicOffset: Long?,
    val apicSize: Int?,
    val canonicalLocation: String,
    val fileName: String,
    val treeAuthority: String?,
    val parentDocId: String?,
    val albumArtUri: String?,
    /**
     * Back-cover (type-4) APIC locator — the back-slot twin of [apicOffset]/[apicSize].
     * Null when no back-cover locator was persisted at ingest time (never-enriched files).
     * Consumed by [LibrarySyncManager.resolveArt]'s back arm via
     * the shared `resolveOneApicSlot` helper.
     */
    val apicOffsetBack: Long? = null,
    val apicSizeBack: Int? = null,
)

/**
 * Accumulator record for a single song's resolved art state.
 * Consumed by [SongDao.batchUpdateArt] to write N songs in one transaction.
 *
 * @param songId          Room primary key.
 * @param artPath         Absolute path to the cached JPEG, or null if no embedded art found.
 * @param nullifyAlbumArt True when the MediaStore albumArtUri probe returned no stream —
 *                        the phantom URI should be cleared (Law P4: absent > phantom).
 * @param apicOffset      Typed-front byte offset to persist — see [writeApicLocator].
 * @param apicSize        Typed-front byte size to persist — see [writeApicLocator].
 * @param writeApicLocator Offsets are written
 *                        ONLY when this is true — a positive typed find + successful bake
 *                        on the resolveArt Tier-1 complement. Default-false rows route
 *                        through the [SongDao.updateArtSync] statement and NEVER
 *                        touch a row's existing `apicOffset`/`apicSize` — failed / MMR-
 *                        fallback / RAF rows retain whatever locator they already carried
 *                        (an unconditional write would destroy FS locators).
 */
data class ArtUpdate(
    val songId: Long,
    val artPath: String?,
    val nullifyAlbumArt: Boolean,
    val apicOffset: Long? = null,
    val apicSize: Int? = null,
    val writeApicLocator: Boolean = false,
    /**
     * Resolved back-cover cache path (`cacheDir/art/{id}_back.jpg`), or null when no
     * back-cover locator was persisted / the RAF read failed / the row has no back
     * cover. Written in the SAME [SongDao.batchUpdateArt] transaction as [artPath] —
     * front and back never commit torn (both slots in ONE @Transaction).
     */
    val artPathBack: String? = null,
    /**
     * Back-slot twin of [apicOffset]/[apicSize]/[writeApicLocator] — see those KDocs.
     * Written ONLY when [writeApicLocatorBack] is true (a positive typed back find +
     * successful bake this cycle). A row whose back offset was already persisted at
     * ingest time (the FS-walker / arbitrated-MS paths) never needs
     * [writeApicLocatorBack] — [artPathBack] alone is refreshed via the plain
     * back-path-only statement.
     */
    val apicOffsetBack: Long? = null,
    val apicSizeBack: Int? = null,
    val writeApicLocatorBack: Boolean = false,
)

/**
 * Sweep-candidate projection for [SongDao.resolvedArtForLivenessSweep] — a resolved row
 * (`artResolved = 1`) carrying at least one non-null art locator. [embeddedArtPath] non-null
 * means a local `cacheDir/art/{id}.jpg` liveness check applies; [embeddedArtPath] null with
 * [albumArtUri] non-null means the MediaStore live-URI probe applies (gated on
 * `embeddedArtPath == null` — a dual-locator row is never probed on its vestigial
 * [albumArtUri]).
 *
 * No `sourceType` column — the sweep never branches on it
 * (unlike [UnresolvedArtWithApic], which genuinely needs it for extractor routing); a
 * "parity" column with no reader is dead weight, not defensive width.
 *
 * **No `embeddedArtPathBack` column either — accepted residual.**
 * Back-cover cache-file liveness is not independently
 * watched; see [com.voxmachinaaudio.player.data.LibrarySyncManager.sweepDeadArt]'s
 * own KDoc for the accepted-residual rationale.
 */
data class ArtLivenessCandidate(
    val id: Long,
    val embeddedArtPath: String?,
    val albumArtUri: String?,
)

/**
 * Narrow projection for the reactive song-list publisher.
 *
 * Carries the column set consumed by [SongEntity.toSong] — and only those.
 * The five Wider-Witness fields (genre, composer, compilation, bpm, initialKey)
 * are deliberately absent (they are not on the domain Song).
 * The six art-resolution / source-scoping fields (artResolved, treeAuthority,
 * parentDocId, sourceType, apicOffset, apicSize) are absent because the
 * reactive publisher's consumers never read them; the queries that DO read
 * them are scoped, narrow, and run elsewhere.
 *
 * Constrains CursorWindow byte-pressure on the hot
 * publisher path; does not address unbounded-N.
 */
data class SongListRow(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long,
    val durationMs: Long,
    val uri: String,
    val albumArtUri: String?,
    val embeddedArtPath: String?,
    val canonicalLocation: String,
    val dateAdded: Long,
    val bitDepth: Int?,
    val sampleRate: Int?,
    val dateModified: Long,
    val mimeType: String?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val albumArtist: String?,
    val lastEnrichedDateModified: Long?,
    val mbid: String?,
    val fileName: String,
    val fileSize: Long?,
    val releaseYear: Int?,
    val compressionType: String?,
    val containerFormat: String?,
    /** Stored codec; read by [toSong] through [codecClassOf]. */
    val codec: String? = null,
)

/**
 * Narrow projection for dedup-grouping rebuild.
 *
 * Carries exactly the fingerprint-input columns ([title], [artist],
 * [durationMs]) plus the membership-insert key ([id]). Nothing else is
 * read by [LogicalSongDao.rebuildMemberships].
 *
 * Carries ~90% less per-row byte mass than a
 * `SELECT * FROM songs`; structurally eliminates the
 * `CursorWindow` overflow mechanism on this path for any realistic
 * library size (would require ~10× growth from current cohort to revive).
 */
data class SongForGrouping(
    val id: Long,
    val title: String,
    val artist: String,
    val durationMs: Long,
)

/**
 * Charta-scoped per-track pressing-provenance projection.
 *
 * Third narrow sibling (alongside [SongListRow] and
 * [SongDao.allSongsForRediscovery]): a small, purpose-built projection carrying
 * ONLY the pressing-provenance fields the Pressing Sheet surfaces —
 * [albumMedia] (source medium), [albumVersion] (edition), [albumCatalogNumber]
 * (catalogue number), [composer], [recordLabel] (record label / publisher), and
 * [albumBarcode] (UPC/EAN). All are nullable; a null or blank value means the
 * tag was absent at extraction and the Charta renders no row for that field
 * (honest absence, charter.§I.1).
 *
 * [id] is the queried track's primary key, carried on the projection so the
 * Charta's render-time guard can synchronously compare it against the
 * currently-displayed song's id (see
 * `ChartaTagColumn` in `NowPlayingScreen.kt`). This is the mechanism that
 * closes the stale-provenance frame-race: `produceState` retains the OLD
 * carrier value across a track-skip key change until the async DB read for
 * the NEW id lands, so without this guard a stale frame could render track
 * A's provenance beside track B's title. The guard prunes the rows to
 * honest-absence whenever [id] does not match the displayed song's id.
 *
 * **`recordLabel` is DISPLAY-ONLY.** It
 * NEVER enters the identity path — no discriminator rank, no [Song] domain
 * field. This projection deliberately bypasses [Song] (the same structural
 * exclusion the four pressing-provenance fields already rely on), so adding it
 * here — rather than to [SongEntity]'s domain-facing surface — is what keeps
 * the exclusion intact. `albumBarcode` DOES also feed the identity cascade
 * (`LibrarySyncManager.resolveTrackDiscriminator`, rank 2) via the SEPARATE
 * [IdentityRecomputeCandidate] projection below — its presence here is only
 * for the Charta's own display row / glyph, not a second identity path.
 *
 * **Do NOT use from library / sort / facet / dedup / playlist / UI-list code
 * paths.** Consumed by the Pressing Sheet via [SongDao.chartaProvenance], and, as a
 * one-shot reader at the moment a card is struck, by the share card
 * (one read of the playing track's tags into the card's
 * frozen snapshot). The prohibition on library, sort, facet, dedup, playlist and UI-list
 * paths stands.
 *
 * The genre, isrc, style, country, producer, engineer, mixer and releaseDate
 * fields are display-only. All eight are already-live [SongEntity] columns; this projection
 * only widens the Charta's read, it writes nothing.
 */
data class ChartaProvenance(
    val id: Long,
    val albumMedia: String?,
    val albumVersion: String?,
    val albumCatalogNumber: String?,
    val composer: String?,
    val recordLabel: String?,
    val albumBarcode: String?,
    val genre: String? = null,
    val isrc: String? = null,
    val style: String? = null,
    val country: String? = null,
    val producer: String? = null,
    val engineer: String? = null,
    val mixer: String? = null,
    val releaseDate: String? = null,
)

/**
 * Charta-scoped ALBUM-level provenance row.
 *
 * **Sibling of [ChartaProvenance], not a reuse.** [ChartaProvenance] carries `id` (for the
 * async id-guard) and `composer` — this projection needs neither: the album page is
 * static (no per-frame track-skip race to guard against), and `composer` varies per track by
 * nature (asserting one album-wide would be fabrication).
 * Reusing [ChartaProvenance] here would drag both as dead weight and blur the narrow-projection
 * boundary. `mbid` (track-level) is likewise absent — only `albumMbid` (release-level) rides
 * here.
 *
 * One row per `songs` track sharing an `albumId` — [SongDao.albumChartaProvenance] returns
 * ALL of them (no `LIMIT`), because the album-level reducer
 * ([com.voxmachinaaudio.player.ui.screens.unanimousOrNull]) must see every track's
 * value to detect a genuine cross-track conflict; a `LIMIT 1` would silently read one
 * arbitrary track as if it spoke for the whole album — the exact representative-track guess
 * the fracture doctrine forbids.
 *
 * **Do NOT use from library / sort / facet / dedup / playlist / UI-list code paths.**
 * Consumed ONLY by the Album Charta via [SongDao.albumChartaProvenance] — same
 * discipline as [ChartaProvenance].
 *
 * The genre, style, country, producer, engineer, mixer and releaseDate fields are
 * display-only. **`isrc` is deliberately NOT added here** — ISRC
 * is a per-recording (per-track) identifier, never an album-level property;
 * it is projected only on
 * [ChartaProvenance] (the Now-Playing, per-track sibling), never here.
 */
data class AlbumChartaProvenanceRow(
    val albumMbid: String?,
    val albumMedia: String?,
    val albumVersion: String?,
    val albumCatalogNumber: String?,
    val recordLabel: String?,
    val albumBarcode: String?,
    val genre: String? = null,
    val style: String? = null,
    val country: String? = null,
    val producer: String? = null,
    val engineer: String? = null,
    val mixer: String? = null,
    val releaseDate: String? = null,
)

/**
 * Charta-scoped per-track back-cover carrier.
 *
 * **Do NOT use from library / sort / facet / dedup / playlist / UI-list code paths.**
 * Consumed ONLY by [com.voxmachinaaudio.player.ui.components.VersoPanel] via
 * [SongDao.versoCarrier] — a fourth narrow sibling, alongside
 * [ChartaProvenance] / [AlbumChartaProvenanceRow] / the measured-source-provenance read.
 *
 * [id] is projected alongside [embeddedArtPathBack] so [VersoPanel]'s render-time guard
 * can synchronously confirm the carrier matches the currently-displayed song before
 * rendering — the same contract [ChartaProvenance.id] serves for the
 * pressing-provenance rows.
 *
 * **Display reads the file, never the network.** [embeddedArtPathBack] is the
 * scan-resolved cache-file path ([SongEntity.embeddedArtPathBack]) — no `albumMbid`, no
 * live fetch, no cache subsystem at display.
 *
 * **Display-only.** Never widened onto [com.voxmachinaaudio.player.data.Song]
 * or any scrobble path.
 */
data class VersoCarrier(
    val id: Long,
    val embeddedArtPathBack: String?,
)

// The FROM clause of the unmeasured work list, shared by `backfillCandidates` and by
// `LoudnessScanFailureDao.countParked`, so the parked count joins `songs` (a failure row whose song is gone is no track)
// and cannot drift from the list the worker drains.
internal const val BACKFILL_CANDIDATE_FROM_JOINS =
    "FROM songs " +
        "LEFT JOIN loudness_measurements AS lm ON lm.songId = songs.id " +
        "LEFT JOIN loudness_scan_failures AS lsf ON lsf.songId = songs.id "
// The four stale-measurement lanes' predicates, each shared by its candidates query and its COUNT
// twin so the two cannot drift (the worker re-measures what the count reports, exactly).
internal const val STALE_LANE_FROM_JOINS =
    "FROM songs " +
        "INNER JOIN loudness_measurements AS lm ON lm.songId = songs.id " +
        "LEFT JOIN loudness_scan_failures AS lsf ON lsf.songId = songs.id "
private const val STALE_TRUE_PEAK_WHERE =
    "WHERE lm.measuredAtMs < :cutoffMs " +
        "AND (lsf.parked IS NULL OR lsf.parked = 0)"
internal const val LOW_BAND_SCALARS_ABSENT_PREDICATE =
    "(lm.lowPeakDbtp IS NULL OR lm.shapingPeakDbtp IS NULL " +
        "OR (lm.lowCornerHz IS NOT NULL AND (lm.shelfLoudnessCross IS NULL OR lm.shapingLoudnessPower IS NULL)) " +
        "OR (lm.lowCornerHz IN (50.0, 63.0, 80.0, 100.0) AND (lm.sourceEnvelopePeakDbtp IS NULL OR lm.scanSampleRateHz IS NULL)) " +
        // No upper-band peak where the scan could have written one. 6000 = 2 * TemperedConstants.UPPER_CORNER_HZ
        // (Nyquist above the corner, `LowBandScanSeries.upperBandMeasurable`); a NULL rate reads as "could have" (absent), a rate at
        // or below 6000 is measured without the figure and never re-measures for it.
        "OR (lm.upperPeakDbtp IS NULL AND (lm.scanSampleRateHz IS NULL OR lm.scanSampleRateHz > 6000)))"
private const val LOW_BAND_UNMEASURED_WHERE =
    "WHERE " + LOW_BAND_SCALARS_ABSENT_PREDICATE + " AND (lsf.parked IS NULL OR lsf.parked = 0)"
// The READY rows: the same predicate, negated, parked or not (the resolver lifts a row with complete scalars whatever its
// retry state). COALESCE makes a NULL comparison count as "absent is false" (ready), the way the candidates query's WHERE
// already treats it. Ready, unmeasured (absent, unparked) and parked (absent, parked) are disjoint and sum to every
// measured row.
private const val LOW_BAND_READY_WHERE =
    "WHERE COALESCE(" + LOW_BAND_SCALARS_ABSENT_PREDICATE + ", 0) = 0"
// The PARKED rows of the low-band lane: measured, the scalars absent, and retry-parked (the worker will not retry them).
// The same predicate constant, so this cannot drift from the unmeasured and ready lanes.
internal const val LOW_BAND_PARKED_WHERE =
    "WHERE " + LOW_BAND_SCALARS_ABSENT_PREDICATE + " AND lsf.parked = 1"
private const val TEMPO_UNMEASURED_WHERE =
    "WHERE lm.tempoGrid IS NULL AND (lsf.parked IS NULL OR lsf.parked = 0)"
private const val STALE_DSD_DECIMATOR_WHERE =
    "WHERE lm.measuredAtMs < :cutoffMs " +
        "AND (lsf.parked IS NULL OR lsf.parked = 0) " +
        "AND (LOWER(songs.mimeType) IN (:dsdMimeTypes) " +
        "OR RTRIM(songs.compressionType) IN (:dsdCompressionTypes))"

/**
 * DAO for cached library songs. Android-edge (Charter §I.6).
 *
 * [allSongs] is reactive via Room's Flow support — re-emits on any table mutation.
 * Art resolution updates rows in batches via [batchUpdateArt] without triggering full re-query.
 */
@Dao
interface SongDao {

    /** Reactive query — emits new list on any songs table change.
     *  Narrow projection — see [SongListRow] KDoc. */
    @Query("""
        SELECT id, title, artist, album, albumId, durationMs, uri, albumArtUri,
               embeddedArtPath, canonicalLocation, dateAdded, bitDepth, sampleRate,
               dateModified, mimeType, trackNumber, discNumber, albumArtist,
               lastEnrichedDateModified, mbid, fileName, fileSize, releaseYear,
               compressionType, containerFormat, codec
        FROM songs
        WHERE id > :afterId
        ORDER BY id
        LIMIT :limit
    """)
    suspend fun allSongsPage(afterId: Long, limit: Int): List<SongListRow>

    /**
     * [allSongsPage] assembled: re-read, in bounded pages, on every committed `songs` change
     * ([songsChangeTicker]).
     */
    fun allSongs(): Flow<List<SongListRow>> =
        tickerDrain(songsChangeTicker()) {
            drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> allSongsPage(afterId, limit) }
        }

    /**
     * Rediscovery-only full-entity reactive flow.
     *
     * Returns `SongEntity` (full 36-column projection) for callers that read
     * Wider-Witness fields (`genre`, `composer`, `compilation`, `bpm`, `initialKey`)
     * directly off the entity — by design these are NOT on the domain `Song`
     * and the narrow [allSongs] projection deliberately omits them.
     *
     * **Do NOT use from UI / playback / dedup / playlist code paths.** Those
     * paths go through [allSongs] → [SongEntity.toSong] → [Song] and are
     * structurally walled off from Wider-Witness fields.
     */
    @Query("SELECT * FROM songs WHERE id > :afterId ORDER BY id LIMIT :limit")
    suspend fun allSongsForRediscoveryPage(afterId: Long, limit: Int): List<SongEntity>

    /** [allSongsForRediscoveryPage] assembled: bounded pages, re-read on every committed `songs` change. */
    fun allSongsForRediscovery(): Flow<List<SongEntity>> =
        tickerDrain(songsChangeTicker()) {
            drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> allSongsForRediscoveryPage(afterId, limit) }
        }

    /** All cached IDs for diff computation. */
    @Query("SELECT id FROM songs WHERE id > :afterId ORDER BY id LIMIT :limit")
    suspend fun allIdsPage(afterId: Long, limit: Int): List<Long>

    /** [allIdsPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun allIds(): List<Long> =
        drainKeyset(SONGS_PAGE_SIZE, { it }) { afterId, limit -> allIdsPage(afterId, limit) }

    /**
     * MediaStore-sourced cached IDs with dateModified for staleness detection.
     * Scoped to SOURCE_MEDIASTORE (0) — the sweeper at
     * [com.voxmachinaaudio.player.data.LibrarySyncManager.sync] computes
     * `deletedIds = cachedIds - mediaStoreIds` and propagates the set to
     * `deleteMediaStoreSongsByIds` AND `deleteArtFiles`. Mixing in
     * SOURCE_FILESYSTEM IDs would orphan their cached art files on every sync.
     * Filesystem-sourced rows are not read here.
     *
     * Carries the stored [IdModified.codec] too:
     * the changed-row leg rebuilds a changed row from the MediaStore cursor, which knows no
     * codec, and keeps the row's stored one from this same read. [IdModified.fileName] and
     * [IdModified.mimeType] ride along so that leg carries the codec only when the rebuilt
     * row still names the same file (MediaStore can reuse an _ID for another file).
     */
    @Query("SELECT id, dateModified, codec, fileName, mimeType FROM songs WHERE sourceType = 0 AND id > :afterId ORDER BY id LIMIT :limit") // SOURCE_MEDIASTORE
    suspend fun allMediaStoreIdsWithModifiedPage(afterId: Long, limit: Int): List<IdModified>

    /** [allMediaStoreIdsWithModifiedPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun allMediaStoreIdsWithModified(): List<IdModified> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> allMediaStoreIdsWithModifiedPage(afterId, limit) }

    /**
     * (canonicalLocation, fileName) pairs for all MediaStore entries.
     * Consumed by [LibrarySyncManager.syncFilesystem] to prevent duplicate indexing when
     * an OEM's MediaStore happens to index a niche file that the filesystem scan also finds.
     */
    @Query("SELECT id, canonicalLocation, fileName FROM songs WHERE sourceType = 0 AND id > :afterId ORDER BY id LIMIT :limit") // SOURCE_MEDIASTORE
    suspend fun allMediaStoreCanonicalLocationAndFileNamesPage(afterId: Long, limit: Int): List<IdCanonicalLocationFileName>

    /** [allMediaStoreCanonicalLocationAndFileNamesPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun allMediaStoreCanonicalLocationAndFileNames(): List<IdCanonicalLocationFileName> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> allMediaStoreCanonicalLocationAndFileNamesPage(afterId, limit) }

    /**
     * (id, canonicalLocation, fileName) for all SOURCE_FILESYSTEM rows.
     *
     * Consumed by the SAF leg of [LibrarySyncManager.syncFilesystem] to dedup against
     * existing FS rows whose PK differs from the new scan item — the overlapping-grant
     * case. The new scan item's synthetic ID derives from `documentUri.toString()`,
     * so the same physical file reached through a different granted tree URI hashes
     * to a different PK and would otherwise hit the `(canonicalLocation, fileName)`
     * unique constraint on upsert.
     */
    @Query("SELECT id, canonicalLocation, fileName FROM songs WHERE sourceType = 1 AND id > :afterId ORDER BY id LIMIT :limit") // SOURCE_FILESYSTEM
    suspend fun allFilesystemCanonicalLocationAndFileNamesPage(afterId: Long, limit: Int): List<IdCanonicalLocationFileName>

    /** [allFilesystemCanonicalLocationAndFileNamesPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun allFilesystemCanonicalLocationAndFileNames(): List<IdCanonicalLocationFileName> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> allFilesystemCanonicalLocationAndFileNamesPage(afterId, limit) }

    /**
     * (id, dateAdded) projection for all SOURCE_FILESYSTEM rows.
     *
     * The SAF leg's MediaAnnalist.buildEntity re-stamps dateAdded
     * with `System.currentTimeMillis() / 1000` on every call. Without preserving the
     * original dateAdded for same-PK rescans, "sort by recently added" becomes
     * "sort by last sync time." Consumer overlays this map onto the upsert batch.
     */
    @Query("SELECT id, dateAdded FROM songs WHERE sourceType = 1 AND id > :afterId ORDER BY id LIMIT :limit") // SOURCE_FILESYSTEM
    suspend fun allFilesystemIdsAndDateAddedPage(afterId: Long, limit: Int): List<IdDateAdded>

    /** [allFilesystemIdsAndDateAddedPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun allFilesystemIdsAndDateAdded(): List<IdDateAdded> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> allFilesystemIdsAndDateAddedPage(afterId, limit) }

    /** (id, dateAdded) projection. */
    data class IdDateAdded(val id: Long, val dateAdded: Long)

    /**
     * SAF-leg canonical projection for the Quiet Annalist per-row mtime gate.
     *
     * Sibling to [IdCanonicalLocationFileName]; carries the extra `dateModified` and `uri`
     * fields the gate predicate at [LibrarySyncManager.applyQuietAnnalistGate] needs.
     * The existing DTO is preserved (three consumers — MS-leg + SAF-leg sidecar Arbiter
     * + niche-prune sweep).
     */
    data class SafCanonicalProjection(
        val id: Long,
        val canonicalLocation: String,
        val fileName: String,
        val dateModified: Long,
        val uri: String,
    )

    /**
     * Per-row mtime + URI projection for all SOURCE_FILESYSTEM rows.
     *
     * Consumed by the SAF leg of [LibrarySyncManager.syncFilesystem] to partition
     * `scanResult.items` into (skippable, lineageBound) via the Quiet Annalist
     * predicate before the `buildEntity` fan-out — avoiding redundant
     * `MediaAnnalist.buildEntity` invocations on unchanged files.
     */
    @Query("SELECT id, canonicalLocation, fileName, dateModified, uri FROM songs WHERE sourceType = ${SongEntity.SOURCE_FILESYSTEM} AND id > :afterId ORDER BY id LIMIT :limit")
    suspend fun allFilesystemCanonicalProjectionPage(afterId: Long, limit: Int): List<SafCanonicalProjection>

    /** [allFilesystemCanonicalProjectionPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun allFilesystemCanonicalProjection(): List<SafCanonicalProjection> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> allFilesystemCanonicalProjectionPage(afterId, limit) }

    /**
     * Lightweight projection for staleness diff. [codec], [fileName] and [mimeType] are read by
     * [allMediaStoreIdsWithModified] only; the
     * filesystem sibling leaves them null.
     */
    data class IdModified(
        val id: Long,
        val dateModified: Long,
        val codec: String? = null,
        val fileName: String? = null,
        val mimeType: String? = null,
    )

    /**
     * (id, canonicalLocation, fileName) projection consumed by two duplicate-detection seams:
     *  - [allMediaStoreCanonicalLocationAndFileNames] — called from the SAF leg of
     *    `LibrarySyncManager.syncFilesystem` (~LSM:2907) to build a set of MS-keyed
     *    `(canonicalLocation, fileName)` pairs; the SAF walker uses this set to suppress
     *    a SAF-scanned file when an MS row already indexes it (duplicate-indexing guard).
     *  - [allFilesystemCanonicalLocationAndFileNames] — called from the MS-leg Arbiter
     *    block (~LSM:1749) to build an FS-row lookup map for cross-source migration
     *    decisions; also documented at its declaration as serving SAF overlapping-grant
     *    dedup (two granted trees overlapping on disk → the lower-priority grant's row
     *    is suppressed).
     */
    data class IdCanonicalLocationFileName(val id: Long, val canonicalLocation: String, val fileName: String)

    /**
     * Insert songs, or update by primary key if a row with the same id already exists.
     *
     * Uses Room's `@Upsert` (INSERT-or-UPDATE-by-PK), NOT `OnConflictStrategy.REPLACE`.
     * Distinction is load-bearing for the invariant of one row per `(folderPath, fileName)`:
     *  - PK conflict (same `id`): UPDATE, idempotent for changedIds path.
     *  - Non-PK unique-index conflict (different `id`, same `(folderPath, fileName)`): **throws**
     *    `SQLiteConstraintException`. Surfaces dual-row attempts loudly instead of silently
     *    REPLACEing the canonical row (e.g., FS-phase niche newIds with non-canonical dedup key
     *    on symlinked paths).
     *
     * The cross-source merge path uses `migrateFsRowToMediaStore @Transaction` to delete the
     * pre-existing FS row before this upsert fires, so legitimate sourceType-flip events do not
     * touch the unique-index conflict path. Any future caller that triggers a unique-index
     * violation here is a bug — the throw is the desired surface.
     */
    @Upsert
    suspend fun upsert(songs: List<SongEntity>)

    /**
     * Delete MediaStore-sourced songs by ID. Scoped to SOURCE_MEDIASTORE (0) to prevent
     * accidental deletion of SOURCE_FILESYSTEM rows when callers compute "deleted" sets
     * from MediaStore-scoped ID queries (e.g. [allMediaStoreIdsWithModified]).
     * Callers must chunk to ≤ [FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS] to avoid overflow.
     */
    @Query("DELETE FROM songs WHERE id IN (:ids) AND sourceType = 0") // SOURCE_MEDIASTORE
    suspend fun deleteMediaStoreSongsByIds(ids: List<Long>)

    /** Delete a single MediaStore-sourced song by ID. Returns the number of rows deleted (0 or 1). */
    @Query("DELETE FROM songs WHERE id = :id AND sourceType = 0") // SOURCE_MEDIASTORE
    suspend fun deleteMediaStoreById(id: Long): Int

    /**
     * Delete filesystem-sourced songs by synthetic ID.
     * Scoped to SOURCE_FILESYSTEM (1) to prevent accidental MediaStore deletion.
     * Callers must chunk to ≤ [FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS].
     */
    @Query("DELETE FROM songs WHERE id IN (:ids) AND sourceType = 1") // SOURCE_FILESYSTEM
    suspend fun deleteFilesystemByIds(ids: List<Long>)

    /** Update art resolution for a single track. Sets artResolved = true. */
    @Query("UPDATE songs SET embeddedArtPath = :path, artResolved = 1 WHERE id = :id")
    suspend fun updateArt(id: Long, path: String?)

    /** Null out phantom MediaStore albumArtUri that doesn't resolve to a stream. */
    @Query("UPDATE songs SET albumArtUri = NULL WHERE id = :id")
    suspend fun nullifyAlbumArt(id: Long)

    // Non-suspend variants used exclusively inside batchUpdateArt @Transaction body.
    // Room does not permit calling suspend functions from a non-suspend @Transaction
    // function; these mirror the same SQL without coroutine overhead.
    @Query("UPDATE songs SET embeddedArtPath = :path, artResolved = 1 WHERE id = :id")
    fun updateArtSync(id: Long, path: String?)

    /**
     * Sibling of [updateArtSync] that ALSO persists the typed-front APIC locator.
     * Called ONLY for [ArtUpdate] rows with
     * `writeApicLocator = true` (a positive typed find + successful bake on the
     * resolveArt Tier-1 complement); every other row uses [updateArtSync] and leaves
     * its existing `apicOffset`/`apicSize` untouched.
     */
    @Query(
        "UPDATE songs SET embeddedArtPath = :path, apicOffset = :apicOffset, " +
            "apicSize = :apicSize, artResolved = 1 WHERE id = :id",
    )
    fun updateArtWithApicSync(id: Long, path: String?, apicOffset: Long?, apicSize: Int?)

    /**
     * Back-cover cache-path writer — the back-slot twin of [updateArtSync]. Does NOT
     * touch `artResolved` (the front write in the same [batchUpdateArt] pass already
     * flips it) — writing it twice in one transaction is harmless but redundant; this
     * query is scoped to exactly the one column it owns. Used when the row's back
     * offset was already persisted at ingest time (no new locator to write this
     * cycle) or when no back cover was found (path = null).
     */
    @Query("UPDATE songs SET embeddedArtPathBack = :path WHERE id = :id")
    fun updateArtBackSync(id: Long, path: String?)

    /**
     * Sibling of [updateArtBackSync] that ALSO persists the typed-back APIC locator.
     * Called ONLY for [ArtUpdate] rows with `writeApicLocatorBack = true` (a positive
     * typed back find + successful bake this cycle) — the back-slot twin of
     * [updateArtWithApicSync]'s conditional-write discipline.
     */
    @Query(
        "UPDATE songs SET embeddedArtPathBack = :path, apicOffsetBack = :apicOffsetBack, " +
            "apicSizeBack = :apicSizeBack WHERE id = :id",
    )
    fun updateArtWithApicBackSync(id: Long, path: String?, apicOffsetBack: Long?, apicSizeBack: Int?)

    @Query("UPDATE songs SET albumArtUri = NULL WHERE id = :id")
    fun nullifyAlbumArtSync(id: Long)

    /**
     * Batch-write art resolution results inside a single database transaction.
     * Room emits one [allSongs] Flow update per transaction, not per row.
     * Called from [LibrarySyncManager.resolveArt] in sub-batches of 50.
     *
     * Invariant: after this call, every song in [updates] has artResolved = 1, AND
     * [ArtUpdate.artPathBack] has landed on
     * [SongEntity.embeddedArtPathBack] in the SAME transaction as the front write —
     * a row's front/back art state can never be observed torn.
     *
     * Rows with `writeApicLocator = true`
     * route through [updateArtWithApicSync] (persists the typed-front offsets); all
     * other rows route through [updateArtSync] (locator untouched). The
     * back slot mirrors this independently via `writeApicLocatorBack`.
     */
    @Transaction
    fun batchUpdateArt(updates: List<ArtUpdate>) {
        for (update in updates) {
            if (update.writeApicLocator) {
                updateArtWithApicSync(update.songId, update.artPath, update.apicOffset, update.apicSize)
            } else {
                updateArtSync(update.songId, update.artPath)
            }
            if (update.writeApicLocatorBack) {
                updateArtWithApicBackSync(update.songId, update.artPathBack, update.apicOffsetBack, update.apicSizeBack)
            } else {
                updateArtBackSync(update.songId, update.artPathBack)
            }
            if (update.nullifyAlbumArt) {
                nullifyAlbumArtSync(update.songId)
            }
        }
    }

    /**
     * (id, treeAuthority, parentDocId) projection for all SOURCE_FILESYSTEM rows.
     *
     * Rows with null treeAuthority/parentDocId (legacy rows or
     * tests) are filtered at the SQL level so deletion-candidate computation in
     * [LibrarySyncManager.syncFilesystem] sees only true SAF-origin rows.
     */
    /**
     * Carries [uri] so [LibrarySyncManager.syncFilesystem]'s
     * per-file deletion prune can consult
     * `WriteBackLock.isLocked` before flagging it a deletion
     * candidate — see that call site's own comment. Read-only projection
     * addition; no schema change (still `SELECT ... FROM songs`, v31).
     */
    data class IdDirKey(val id: Long, val treeAuthority: String, val parentDocId: String, val uri: String)

    @Query(
        "SELECT id, treeAuthority, parentDocId, uri FROM songs " +
            "WHERE sourceType = 1 AND treeAuthority IS NOT NULL AND parentDocId IS NOT NULL AND id > :afterId ORDER BY id LIMIT :limit"
    )
    suspend fun allFilesystemDirKeysPage(afterId: Long, limit: Int): List<IdDirKey>

    /** [allFilesystemDirKeysPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun allFilesystemDirKeys(): List<IdDirKey> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> allFilesystemDirKeysPage(afterId, limit) }

    /**
     * Probe-candidate URIs for a hierarchical root.
     *
     * Returns up to [limit] `uri` strings from SOURCE_FILESYSTEM rows whose
     * [SongEntity.parentDocId] is exactly [rootDocId] OR starts with "$rootDocId/",
     * **one file per distinct [SongEntity.parentDocId]** (i.e. one file per distinct folder).
     *
     * Diversity rationale: without GROUP BY, SQLite returns the lowest-rowid rows first
     * (insertion order with no ORDER BY), which cluster in one folder. A single-folder
     * rename/move then staleifies the entire sample → all-fail → wrong-hide of an
     * otherwise reachable root. Grouping by parentDocId ensures the sample spans up to
     * [limit] distinct folders, so one folder's stale state cannot flip the whole probe.
     *
     * Index usage: GROUP BY on the indexed column `parentDocId` (covered by the
     * `(treeAuthority, parentDocId)` index on [SongEntity]) does NOT force a full-table
     * scan; SQLite walks the index segments and picks one row per segment — O(N_folders)
     * with the same index reads as the un-grouped query. ORDER BY RANDOM() is
     * intentionally absent — it would force a full scan.
     *
     * The `(treeAuthority, parentDocId)` index ([SongEntity] :61) is consulted for
     * the prefix range. SQLite's LIKE is prefix-anchored here (no leading wildcard),
     * so the index is used efficiently.
     *
     * Residuals (within fail-open — safe direction, never wrong-hide/wrong-delete):
     *  - **Flat library** (all files in ONE folder): GROUP BY yields 1 candidate < probe
     *    threshold → root permanently fail-open → removal NOT detected for this shape.
     *  - **Alphabetical clustering**: LIMIT picks the [limit] lowest `parentDocId`s by index
     *    order, so a simultaneous move of the alphabetically-first ≤[limit] folders can still
     *    all-fail. A single-folder move (the target case) cannot — other folders still pass.
     */
    @Query(
        "SELECT uri FROM songs WHERE sourceType = 1 AND treeAuthority = :treeAuthority " +
            "AND (parentDocId = :rootDocId OR parentDocId LIKE :rootDocIdPrefix ESCAPE '\\') " +
            "GROUP BY parentDocId LIMIT :limit"
    )
    suspend fun probeUrisForHierarchicalRoot(
        treeAuthority: String,
        rootDocId: String,
        rootDocIdPrefix: String,
        limit: Int,
    ): List<String>

    /**
     * Probe-candidate URIs for an opaque root.
     *
     * Returns up to [limit] `uri` strings from SOURCE_FILESYSTEM rows under
     * [treeAuthority], regardless of [SongEntity.parentDocId] (opaque docIds carry
     * no hierarchical structure — authority-only scoping),
     * **one file per distinct [SongEntity.parentDocId]** (one file per distinct folder).
     *
     * Diversity rationale: without GROUP BY, the un-ordered result clusters in the
     * lowest-rowid folder. A single-folder move staleifies the entire sample → all-fail →
     * wrong-hide. GROUP BY parentDocId samples one file from each folder; a single-folder
     * stale state cannot fail the whole sample if other folders remain reachable.
     *
     * Index usage: GROUP BY on the indexed column `parentDocId` does NOT force a full-table
     * scan — SQLite uses the index segments directly. ORDER BY RANDOM() is intentionally
     * absent (full scan).
     *
     * Residuals (same as the hierarchical query, within fail-open): a flat single-folder
     * library yields 1 candidate < probe threshold → permanently fail-open (removal not
     * detected for that shape); LIMIT picks the [limit] lowest `parentDocId`s by index order,
     * so only a simultaneous move of the alphabetically-first ≤[limit] folders can all-fail.
     */
    @Query(
        "SELECT uri FROM songs WHERE sourceType = 1 AND treeAuthority = :treeAuthority " +
            "GROUP BY parentDocId LIMIT :limit"
    )
    suspend fun probeUrisForOpaqueRoot(
        treeAuthority: String,
        limit: Int,
    ): List<String>

    /**
     * Projection carrying the full [SongListRow] column set PLUS [treeAuthority] and [parentDocId]
     * for root-key dispatch.
     *
     * This projection is the SINGLE
     * reactive publisher read for the VM library feed (paged, see [availableSongs]) — it drives BOTH
     * the unfiltered `_allSongs`/`allSongsUnfiltered` and the hide-filtered `_filteredSongs`. One
     * 29-col read is net-cheaper than two (25-col + 29-col): the extra columns vs the narrow
     * [SongListRow] are a negligible cost against a whole second full-table read + O(N)
     * map per emission.
     *
     * Cross-reference: [treeAuthority]/[parentDocId]-carrying MediaStore rows are ALSO
     * structurally excluded from the revoke-delete cascade by [deleteByTreeAndPrefix]'s
     * and [deleteByTreeAuthority]'s `sourceType = 1` guard — not only by the hide
     * filter this projection feeds.
     */
    data class RootKeyedRow(
        // Full SongListRow columns:
        val id: Long,
        val title: String,
        val artist: String,
        val album: String,
        val albumId: Long,
        val durationMs: Long,
        val uri: String,
        val albumArtUri: String?,
        val embeddedArtPath: String?,
        val canonicalLocation: String,
        val dateAdded: Long,
        val bitDepth: Int?,
        val sampleRate: Int?,
        val dateModified: Long,
        val mimeType: String?,
        val trackNumber: Int?,
        val discNumber: Int?,
        val albumArtist: String?,
        val lastEnrichedDateModified: Long?,
        val mbid: String?,
        val fileName: String,
        val fileSize: Long?,
        val releaseYear: Int?,
        val compressionType: String?,
        val containerFormat: String?,
        // Root-key fields for dispatch:
        val treeAuthority: String?,
        val parentDocId: String?,
        // Origin field for fail-open dispatch:
        // the CANONICAL signal for "is this row MediaStore-origin" — see isRowAvailable KDoc.
        val sourceType: Int,
        // Stored codec; read by toSong() through codecClassOf.
        val codec: String? = null,
    )

    /**
     * One bounded page of the library list: up to [limit] rows with `id > [afterId]`, in id order.
     * The reactive hide-filter feed is assembled from these pages ([availableSongs]); no
     * statement's cursor steps past one CursorWindow, so a concurrent delete cannot shrink a read
     * between window refills.
     *
     * Same rows as [allSongs] in the unfiltered case. VM-layer code (PlaybackViewModel) post-filters
     * the assembled list against [unreachableRoots] using hierarchical/opaque root dispatch and maps
     * each [RootKeyedRow] to a [Song].
     *
     * **Why this query carries the root-key fields:**
     * The hide filter needs [treeAuthority]/[parentDocId] for root-key dispatch, which the
     * narrow [SongListRow] omits. This 29-col projection is the SINGLE
     * VM publisher read: the ViewModel drives BOTH `_allSongs` (unfiltered) and
     * `_filteredSongs` (filtered) from one assembled list.
     *
     * **[allSongs]'s row set and projection MUST NOT change** (it remains for [MusicRepository]'s
     * own internal flows; only its read form is paged, the same rows in id order). `_allSongs`/`allSongsUnfiltered` stay unfiltered — the VM
     * assigns them the UNFILTERED `RootKeyedRow.toSong()` mapping, byte-for-byte equal to
     * what `allSongs()` produced (proven by `ToSongParityTest`). The VM does not subscribe
     * to [allSongs] for `_allSongs`; it derives both feeds from this one list.
     */
    @Query("""
        SELECT id, title, artist, album, albumId, durationMs, uri, albumArtUri,
               embeddedArtPath, canonicalLocation, dateAdded, bitDepth, sampleRate,
               dateModified, mimeType, trackNumber, discNumber, albumArtist,
               lastEnrichedDateModified, mbid, fileName, fileSize, releaseYear,
               compressionType, containerFormat,
               treeAuthority, parentDocId, sourceType, codec
        FROM songs
        WHERE id > :afterId
        ORDER BY id
        LIMIT :limit
    """)
    suspend fun availableSongsPage(afterId: Long, limit: Int): List<RootKeyedRow>

    /**
     * The library list as one `List` per emission: [availableSongsPage] pages drained in id order and
     * re-read on every committed `songs` change ([songsChangeTicker]); the ticker's re-run after the
     * last change is what makes a list assembled across a write converge.
     */
    fun availableSongs(): Flow<List<RootKeyedRow>> =
        tickerDrain(songsChangeTicker()) { drainKeyset(SONGS_PAGE_SIZE, { it.id }, ::availableSongsPage) }

    /**
     * Change ticker for the library list: re-runs on every committed change to `songs`
     * (Room 2.8.4 `FlowBuilder` / `InvalidationTracker`, no equality dedupe, UPDATE-only writes
     * included), so each emission is a cue to re-read the list, not a value. Never add
     * `distinctUntilChanged` — an unchanged count after a change would swallow the cue.
     * See [availableSongs].
     */
    @Query("SELECT COUNT(*) FROM songs")
    fun songsChangeTicker(): Flow<Long>

    /** Delete all cached songs. Used for full rescan. */
    @Query("DELETE FROM songs")
    suspend fun deleteAll()


    /**
     * APIC locator projection for the re-tag invalidation diff-step.
     *
     * Callers MUST chunk to ≤ [FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS] to avoid
     * SQLite IN-clause overflow (999 bind parameters on Android).
     */
    @Query("SELECT id AS songId, apicOffset, apicSize FROM songs WHERE id IN (:ids)")
    suspend fun apicLocatorsByIds(ids: List<Long>): List<ApicLocator>

    /**
     * Niche fallback-row candidates for the schema-version sentinel pass.
     *
     * Narrow three-column projection — heap-bounded by niche-row count (artist = '<unknown>'
     * and sourceType = 1). Yields only the rows that the sentinel pass needs to re-extract.
     */
    @Query("SELECT id AS songId, fileName, title FROM songs WHERE sourceType = 1 AND artist = '<unknown>' AND id > :afterId ORDER BY id LIMIT :limit")
    suspend fun fallbackCandidatesPage(afterId: Long, limit: Int): List<FallbackCandidateRow>

    /** [fallbackCandidatesPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun fallbackCandidates(): List<FallbackCandidateRow> =
        drainKeyset(SONGS_PAGE_SIZE, { it.songId }) { afterId, limit -> fallbackCandidatesPage(afterId, limit) }

    /**
     * Mass-zero [SongEntity.dateModified] for sentinel-matched IDs.
     *
     * Zeroing dateModified causes the staleness diff in the next sync() pass to treat
     * these rows as stale, triggering a re-extraction of their ID3v2 tags.
     *
     * Scoped to sourceType = 1 defensively — even if the IN-list contains a stray
     * MediaStore ID, no MediaStore row is mutated.
     *
     * Callers MUST chunk to ≤ [FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS].
     */
    @Query("UPDATE songs SET dateModified = 0 WHERE id IN (:ids) AND sourceType = 1")
    suspend fun zeroDateModifiedByIds(ids: List<Long>)

    /**
     * Projection for resolveArt — one bounded page (up to [limit] rows with `id > [afterId]`, in id
     * order) of the unresolved rows with their APIC locator (if any). [LibrarySyncManager.resolveArt]
     * drains it with [forEachKeysetPage]; the keyset keeps a row that fails to resolve from being
     * read again in the same pass.
     *
     * [SOURCE_FILESYSTEM] rows with non-null [apicOffset] use the RAF APIC read path;
     * all other rows use MediaMetadataRetriever.
     *
     * Carries [UnresolvedArtWithApic.albumArtUri]. The wider per-row heap cost is accepted
     * in exchange for eliminating the
     * secondary `albumArtUriById` fetch in the phantom-URI sub-path. Note: [albumArtUri]
     * is captured at projection time; if a prior chunk's phantom-nullification has set the
     * URI to null, subsequent chunks reading the projected page may see the stale
     * pre-null value. The phantom-URI check at LSM:1796 will fire redundantly in this case
     * — a benign no-op write since the DB is already null. SAF persisted-permission
     * revocation between page read and consumption also resolves correctly: the phantom-URI
     * probe catches the unresolvable URI via the `catch (_: Exception) { false }` arm,
     * `nullifyAlbumArt = true` fires, and the final DB state is identical to a
     * per-row-fetch outcome.
     */
    @Query(
        "SELECT id AS songId, uri, sourceType, apicOffset, apicSize, canonicalLocation, fileName, " +
            "treeAuthority, parentDocId, albumArtUri, apicOffsetBack, apicSizeBack FROM songs " +
            "WHERE artResolved = 0 AND id > :afterId ORDER BY id LIMIT :limit"
    )
    suspend fun unresolvedArtPage(afterId: Long, limit: Int): List<UnresolvedArtWithApic>

    /** Count of rows still awaiting art resolution — the progress total for [LibrarySyncManager.resolveArt]. */
    @Query("SELECT COUNT(*) FROM songs WHERE artResolved = 0")
    suspend fun unresolvedArtCount(): Int

    /**
     * Resolved rows (`artResolved = 1`) claiming a restorable art locator — either a cache-file
     * path ([embeddedArtPath]) or a live MediaStore URI ([albumArtUri]). Feeds the
     * liveness sweep ([LibrarySyncManager.sweepDeadArt]), which probes each locator and
     * re-arms (`artResolved = 0`, via [rearmArtForLivenessSweep]) rows whose locator has gone
     * dead — deleted cache file, evicted MediaStore thumbnail, OS cache eviction — restoring
     * the row for the next [LibrarySyncManager.resolveArt] pass.
     *
     * Genuinely-artless rows (`artResolved = 1` with BOTH locators null) are excluded by the
     * `WHERE` clause — they have no locator that could go dead, so re-arming them would churn
     * forever.
     */
    @Query(
        "SELECT id, embeddedArtPath, albumArtUri FROM songs " +
            "WHERE artResolved = 1 AND (embeddedArtPath IS NOT NULL OR albumArtUri IS NOT NULL) AND id > :afterId ORDER BY id LIMIT :limit"
    )
    suspend fun resolvedArtForLivenessSweepPage(afterId: Long, limit: Int): List<ArtLivenessCandidate>

    /** [resolvedArtForLivenessSweepPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun resolvedArtForLivenessSweep(): List<ArtLivenessCandidate> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> resolvedArtForLivenessSweepPage(afterId, limit) }

    /**
     * Re-arms rows whose claimed art locator was found dead by the liveness sweep
     * ([LibrarySyncManager.sweepDeadArt]) — clears `artResolved` so the next
     * [LibrarySyncManager.resolveArt] pass re-extracts them. Mirrors the
     * chunking discipline of [zeroDateModifiedByIds] / [deleteMediaStoreSongsByIds].
     *
     * Callers MUST chunk [ids] to ≤ [FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS].
     */
    @Query("UPDATE songs SET artResolved = 0 WHERE id IN (:ids)")
    suspend fun rearmArtForLivenessSweep(ids: List<Long>)

    /**
     * Narrow single-column lookup: [SongEntity.canonicalLocation] for a given song ID.
     *
     * Used in [LibrarySyncManager.resolveArt] for the sidecar fallback — the SAF-era
     * art finder consumes (treeAuthority, parentDocId) for SAF rows and the canonical
     * location for MS rows. Returns null when the row does not exist.
     */
    @Query("SELECT canonicalLocation FROM songs WHERE id = :id")
    suspend fun canonicalLocationById(id: Long): String?

    /**
     * Atomic read+diff+write transaction for the changedIds path of niche fan-out.
     *
     * Reads existing [ApicLocator] for the entities' IDs, computes which rows have a
     * CHANGED locator (externally re-tagged files), then upserts. Returns the list of
     * song IDs whose cached `{songId}.jpg` is now stale and must be deleted by the caller
     * (FS I/O outside the transaction; FS cannot participate in SQLite transactions).
     *
     * Race closure: [@Transaction] wraps both the chunked read and the upsert; concurrent
     * sync() invocations serialize at the SQLite-writer boundary. The read-then-write race
     * window is closed inside this method, NOT by an external mutex.
     *
     * Crash-coherence ordering: row first, then FS. If upsert throws, FS is not touched
     * and on-disk JPEGs remain coherent with unchanged old rows. If FS delete throws after
     * a successful upsert, the row carries the new apicOffset with artResolved=false
     * (entities built fresh by buildEntity) and resolveArt's next pass re-extracts and
     * overwrites `{songId}.jpg`, self-healing the stale leak. Brief UI consequence:
     * between upsert and the next resolveArt completion the row reads as art-unresolved
     * (no embeddedArtPath); UI shows no art briefly. Acceptable cost of crash-coherence.
     */
    @Transaction
    suspend fun upsertWithStaleArtDetection(entities: List<SongEntity>): List<Long> {
        // Chunked read — SQLite IN() bind-parameter limit is 999 on Android
        // (FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS).
        val existing: Map<Long, ApicLocator> = entities.map { it.id }
            .chunked(FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS)
            .flatMap { chunk -> apicLocatorsByIds(chunk) }
            .associateBy { it.songId }
        val staleArtIds: List<Long> = entities.filter { entity ->
            val ex = existing[entity.id] ?: return@filter false
            ex.apicOffset != entity.apicOffset || ex.apicSize != entity.apicSize
        }.map { it.id }
        upsert(entities)
        return staleArtIds
    }


    /**
     * All SOURCE_FILESYSTEM rows with albumId = 0 for the one-time backfill pass.
     *
     * Double predicate is load-bearing: `albumId == 0` alone could match corrupt
     * MediaStore rows (Android returns 0L on null ALBUM_ID columns); the
     * `sourceType = 1` guard confines the backfill to SOURCE_FILESYSTEM rows only.
     *
     * Consumed by [LibrarySyncManager.syncFilesystem] before the filesystem
     * reachability gate. Pure Room work — no filesystem access required.
     */
    @Query("SELECT * FROM songs WHERE sourceType = ${SongEntity.SOURCE_FILESYSTEM} AND albumId = 0 AND id > :afterId ORDER BY id LIMIT :limit")
    suspend fun getSourceFilesystemRowsWithZeroAlbumIdPage(afterId: Long, limit: Int): List<SongEntity>

    /** [getSourceFilesystemRowsWithZeroAlbumIdPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun getSourceFilesystemRowsWithZeroAlbumId(): List<SongEntity> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> getSourceFilesystemRowsWithZeroAlbumIdPage(afterId, limit) }

    /**
     * Upserts the pre-computed backfill rows in a single SQLite transaction.
     *
     * Called by [LibrarySyncManager.syncFilesystem] after the
     * one-time backfill computes synthetic albumIds for stale SOURCE_FILESYSTEM rows.
     * The fetch (`getSourceFilesystemRowsWithZeroAlbumId`) runs outside the transaction;
     * this is deliberate — the backfill runs once at startup under exclusive IO dispatcher
     * ownership, so the read→compute→write window is bounded by the coroutine's sequential
     * execution and cannot interleave with other writers on the same dispatcher context.
     */
    @Transaction
    suspend fun backfillFilesystemAlbumIds(rows: List<SongEntity>) = upsert(rows)



    /**
     * Look up the primary key of a SOURCE_FILESYSTEM row by its canonical (folderPath, fileName).
     *
     * Used in the MediaStore newId ingest path to detect pre-existing filesystem rows that
     * must be migrated before the MS row is upserted. The new composite unique index
     * `(folderPath, fileName)` would reject the MS upsert if the FS row is not deleted first.
     *
     * Returns null when no SOURCE_FILESYSTEM row exists for the given path pair.
     */
    @Query("SELECT id FROM songs WHERE sourceType = 1 AND canonicalLocation = :canonicalLocation AND fileName = :fileName LIMIT 1")
    suspend fun findRowByCanonicalLocation(canonicalLocation: String, fileName: String): Long?

    /**
     * Atomic migration: delete a SOURCE_FILESYSTEM row and upsert the replacement
     * SOURCE_MEDIASTORE entity in a single Room transaction.
     *
     * Cross-source merge ordering: the delete MUST precede the upsert
     * because the new composite unique index `(folderPath, fileName)` would reject the MS
     * upsert if the FS row is still present. The `@Transaction` boundary closes the
     * concurrent-sync race window: no other writer can interleave between the two operations.
     *
     * A thin caller of [repossessCanonicalKeyAndUpsert]: this method IS the FS→MS special
     * case of that source-agnostic primitive, so it
     * delegates rather than duplicating the delete+upsert (and so also inherits the
     * `song_split_override` transfer — a user's manual split on the FS row survives this
     * migration instead of silently CASCADE-evaporating).
     *
     * Art-file delete is intentionally outside this transaction — file I/O cannot participate
     * in SQLite transactions. If the file delete throws after a successful migration,
     * [LibrarySyncManager.resolveArt] overwrites the leaked JPEG on its next pass (self-healing).
     *
     * Caller MUST invoke [LibrarySyncManager.deleteArtFiles] with `setOf(fsRowId)` after
     * this method returns, while still holding no SQLite transaction, to clean up the
     * art file for the migrated FS row.
     */
    @Transaction
    suspend fun migrateFsRowToMediaStore(fsRowId: Long, msEntity: SongEntity) {
        repossessCanonicalKeyAndUpsert(fsRowId, SongEntity.SOURCE_FILESYSTEM, msEntity)
    }

    /** The row currently holding a `(canonicalLocation, fileName)` key — id + its sourceType. */
    data class CanonicalKeyHolder(val id: Long, val sourceType: Int)

    /**
     * Find the row (of ANY sourceType) that currently holds `(canonicalLocation, fileName)`,
     * EXCLUDING the caller's own row [excludeId]. Returns its id + sourceType, or null if the
     * key is free (or held only by [excludeId] itself).
     *
     * Unlike [findRowByCanonicalLocation] (which is `sourceType = 1`-scoped for the newId FS→MS
     * merge), this is source-AGNOSTIC: the changed-path collision that crashes on MediaStore
     * `_ID` reuse can be MS-vs-FS OR MS-vs-MS. `excludeId` is applied IN the SQL (not a Kotlin
     * post-filter) so `LIMIT 1` can never return the caller's own row and miss the true holder.
     */
    @Query(
        "SELECT id, sourceType FROM songs " +
            "WHERE canonicalLocation = :canonicalLocation AND fileName = :fileName " +
            "AND id != :excludeId LIMIT 1",
    )
    suspend fun findAnyRowHoldingCanonicalKey(
        canonicalLocation: String,
        fileName: String,
        excludeId: Long,
    ): CanonicalKeyHolder?

    /**
     * `song_split_override` existence check by songId. `songId` is the table's `@PrimaryKey`,
     * so `EXISTS` short-circuits on the first (only possible) match — O(1) against the PK index.
     *
     * Repossession-only helper: [repossessCanonicalKeyAndUpsert] uses this to capture the
     * loser row's split-decision state BEFORE its `songs` row (and CASCADE children, including
     * `song_split_override`) are deleted.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM song_split_override WHERE songId = :songId)")
    suspend fun hasSplitOverride(songId: Long): Boolean

    /**
     * `INSERT OR IGNORE` into `song_split_override`. IGNORE (not REPLACE) is deliberate: if
     * [songId] (the winner) already carries its own split override, that pre-existing decision
     * must not be perturbed by the transfer — the PK conflict is silently absorbed.
     *
     * Repossession-only helper: see [repossessCanonicalKeyAndUpsert].
     */
    @Query("INSERT OR IGNORE INTO song_split_override (songId) VALUES (:songId)")
    suspend fun insertSplitOverrideIfAbsent(songId: Long)

    /**
     * Repossess a `(canonicalLocation, fileName)` key: delete the different-id row currently
     * holding it, then upsert [replacement], in one transaction — the source-agnostic
     * generalization of the delete+upsert pattern, applied to any per-row re-key of a
     * surviving file. Callers: [migrateFsRowToMediaStore] (the FS→MS newIds merge) and the
     * changed-path collision; further per-row re-key callers may be added.
     *
     * The stale row is deleted via the EXISTING sourceType-scoped delete matching
     * [staleSourceType] (never an unscoped delete) so the deliberate cross-source deletion
     * protection is preserved: [deleteFilesystemByIds] for SOURCE_FILESYSTEM, [deleteMediaStoreById]
     * for SOURCE_MEDIASTORE. Delete precedes upsert (the composite unique
     * index would reject the upsert while the stale row is present); the `@Transaction` closes
     * the concurrent-sync race window.
     *
     * **`song_split_override` TRANSFER (NOT self-healing):** repossession is a
     * RE-KEY of a surviving file, not a scan-deletion. Deleting the loser's `songs` row CASCADE-
     * fires `song_split_override` (`ON DELETE CASCADE`, PK = `songId`) — the row's existence IS
     * the user's manual "split this track into its own group" decision, and
     * it is genuine, non-regenerable user data. Left unhandled, the cascade silently evaporates
     * that decision and the winner id does not inherit it, so the next dedup pass reverses the
     * user's intent with no crash and no signal. [hasSplitOverride] is read BEFORE the delete;
     * if the loser carried an override, [insertSplitOverrideIfAbsent] re-asserts it under the
     * winner's id AFTER the upsert (so `replacement.id` exists to satisfy the FK) — both inside
     * this same `@Transaction`, so the transfer is atomic with the re-key (all-or-nothing rollback
     * on failure). `song_logical_membership` (also CASCADE) is NOT transferred here: it is a
     * derived table, fully rebuilt by [LogicalSongDao.rebuildMemberships] on the next dedup pass
     * from `songs` + `song_split_override`, so the winner id re-derives correct membership once
     * the split override above (its true input) has survived the re-key. `user_dedup_overrides`
     * is `ON DELETE SET NULL`, not CASCADE, and is left alone.
     *
     * **`pending_enrichment` carry:** the AcoustID queue row (and its `enrichment_candidate`
     * children) at [staleId] is moved to `replacement.id` by [carryPendingEnrichment], so the
     * re-key does not re-admit the song. The carry is guarded so none of its statements can fail
     * in a reachable state (see its KDoc), and it runs in this same transaction: a disk or
     * database failure fails the carry and the upsert together, as it would any write here.
     *
     * Art-file delete is intentionally OUTSIDE this transaction (file I/O cannot participate in a
     * SQLite transaction; self-healing via [LibrarySyncManager.resolveArt] — true for the ART
     * file only, NOT for `song_split_override`, which is handled inside this transaction above).
     * Caller MUST invoke [LibrarySyncManager.deleteArtFiles] with the repossessed [staleId] after
     * this returns.
     *
     * **Other callers:** also wired to the SAF docid-rotation refresh
     * in `LibrarySyncManager.syncFilesystem`'s `toUpsert` filter
     * (`staleSourceType = SOURCE_FILESYSTEM`) and to the sidecar-cultured MS→SAF authority handoff
     * in [applySidecarCulturedDedupGate] (`staleSourceType = SOURCE_MEDIASTORE`). Both
     * call sites live inside a `.filter{}` predicate over a batch, so both wrap this call in
     * `runCatching` and exclude the row from the batch on either outcome — see each call site's
     * KDoc for the fail-soft rationale.
     */
    @Transaction
    suspend fun repossessCanonicalKeyAndUpsert(staleId: Long, staleSourceType: Int, replacement: SongEntity) {
        val loserHadSplit = hasSplitOverride(staleId)
        when (staleSourceType) {
            SongEntity.SOURCE_FILESYSTEM -> deleteFilesystemByIds(listOf(staleId))
            else -> deleteMediaStoreById(staleId) // SOURCE_MEDIASTORE (the only other source type)
        }
        upsert(listOf(replacement))
        // Must run AFTER upsert: song_split_override.songId has an FK to songs.id, so
        // replacement.id must already exist in `songs` before this insert is legal.
        if (loserHadSplit) insertSplitOverrideIfAbsent(replacement.id)
        carryPendingEnrichment(staleId, replacement.id)
    }

    /**
     * Move the AcoustID queue row and its candidates from [oldId] to [newId] so a re-key does not
     * re-admit the song. Does nothing when [oldId] has no row (the common case) or [newId] already
     * has one; the old rows then stay at the old id.
     *
     * Copy, move, delete in that order: the candidate foreign key has no update cascade, and
     * deleting the parent first would cascade the candidates away. No statement can fail in a
     * state the guard admits: `pending_enrichment`'s only key is `songId` (the destination has no
     * row) and it has no unique index or check constraint, so the column-for-column copy cannot
     * collide or leave a NOT NULL column null; `enrichment_candidate` has a unique key only on
     * `(songId, rank)`, and the destination has no parent row, so it has no candidates, so the
     * move cannot collide, and the copied parent satisfies the foreign key; the old candidates
     * are gone after the move, so the delete cascades nothing. The carry runs inside the upsert's
     * transaction, so a disk or database failure fails the carry and the upsert together, as it
     * would for any other write in that transaction.
     */
    private suspend fun carryPendingEnrichment(oldId: Long, newId: Long) {
        if (!hasPendingEnrichment(oldId) || hasPendingEnrichment(newId)) return
        copyPendingEnrichment(oldId, newId)
        moveEnrichmentCandidates(oldId, newId)
        deletePendingEnrichment(oldId)
    }

    /** `pending_enrichment` existence check by songId. Re-key carry helper. */
    @Query("SELECT EXISTS(SELECT 1 FROM pending_enrichment WHERE songId = :songId)")
    suspend fun hasPendingEnrichment(songId: Long): Boolean

    /** Copy the `pending_enrichment` row of [oldId] to [newId], every column. Re-key carry helper. */
    @Query(
        "INSERT INTO pending_enrichment (songId, stage, fingerprint, recordingMbid, score, " +
            "fetchedTitle, fetchedArtist, attemptCount, lastAttemptAtMs, failureReason, createdAtMs, " +
            "updatedAtMs, attestedAtMs, submittedAtMs, submissionId, submissionStatus, fetchedGenre, " +
            "fetchedIsrc, fetchedComposer, fetchedProducer, fetchedMixer, fetchedEngineer, " +
            "readmitCount, reviewedAtMs) " +
            "SELECT :newId, stage, fingerprint, recordingMbid, score, " +
            "fetchedTitle, fetchedArtist, attemptCount, lastAttemptAtMs, failureReason, createdAtMs, " +
            "updatedAtMs, attestedAtMs, submittedAtMs, submissionId, submissionStatus, fetchedGenre, " +
            "fetchedIsrc, fetchedComposer, fetchedProducer, fetchedMixer, fetchedEngineer, " +
            "readmitCount, reviewedAtMs " +
            "FROM pending_enrichment WHERE songId = :oldId"
    )
    suspend fun copyPendingEnrichment(oldId: Long, newId: Long)

    /** Re-point the `enrichment_candidate` rows of [oldId] at [newId]; the new parent must exist. Re-key carry helper. */
    @Query("UPDATE enrichment_candidate SET songId = :newId WHERE songId = :oldId")
    suspend fun moveEnrichmentCandidates(oldId: Long, newId: Long)

    /** Delete the `pending_enrichment` row of [songId]. Re-key carry helper. */
    @Query("DELETE FROM pending_enrichment WHERE songId = :songId")
    suspend fun deletePendingEnrichment(songId: Long)


    /**
     * Every scan directory cache row, read as [scanDirCachePage] pages in `(treeAuthority, parentDocId)`
     * order ([drainKeysetBy]). The key is the table's own primary key; the empty-string seed sorts below
     * every real key because a content tree URI always names its provider authority (the scan skips a
     * root URI without one).
     */
    suspend fun allScanDirCache(): List<ScanDirCacheEntity> =
        drainKeysetBy(
            DIR_CACHE_PAGE_SIZE,
            DirCacheKey(TEXT_KEYSET_START, TEXT_KEYSET_START),
            { DirCacheKey(it.treeAuthority, it.parentDocId) },
        ) { after, limit -> scanDirCachePage(after.treeAuthority, after.parentDocId, limit) }

    /**
     * One bounded page of [allScanDirCache]: the rows after the key `([afterAuthority], [afterDocId])`.
     * The row-value comparison is spelled out, `a > :a OR (a = :a AND b > :b)`, so it does not depend on
     * the platform SQLite's row-value support.
     */
    @Query(
        "SELECT * FROM filesystem_dir_cache WHERE treeAuthority > :afterAuthority " +
            "OR (treeAuthority = :afterAuthority AND parentDocId > :afterDocId) " +
            "ORDER BY treeAuthority, parentDocId LIMIT :limit"
    )
    suspend fun scanDirCachePage(afterAuthority: String, afterDocId: String, limit: Int): List<ScanDirCacheEntity>

    /** Composite-key projection — the SAF-era (treeAuthority, parentDocId) shape. */
    data class DirCacheKey(val treeAuthority: String, val parentDocId: String)

    /** Every scan directory cache key, read as [scanDirCacheKeysPage] pages in key order ([drainKeysetBy]); same seed as [allScanDirCache]. */
    suspend fun allScanDirCacheKeys(): List<DirCacheKey> =
        drainKeysetBy(DIR_CACHE_PAGE_SIZE, DirCacheKey(TEXT_KEYSET_START, TEXT_KEYSET_START), { it }) { after, limit ->
            scanDirCacheKeysPage(after.treeAuthority, after.parentDocId, limit)
        }

    /** One bounded page of [allScanDirCacheKeys]; the same key order and comparison as [scanDirCachePage]. */
    @Query(
        "SELECT treeAuthority, parentDocId FROM filesystem_dir_cache WHERE treeAuthority > :afterAuthority " +
            "OR (treeAuthority = :afterAuthority AND parentDocId > :afterDocId) " +
            "ORDER BY treeAuthority, parentDocId LIMIT :limit"
    )
    suspend fun scanDirCacheKeysPage(afterAuthority: String, afterDocId: String, limit: Int): List<DirCacheKey>

    @Upsert
    suspend fun upsertDirCache(entries: List<ScanDirCacheEntity>)

    @Query("DELETE FROM filesystem_dir_cache")
    suspend fun deleteAllScanDirCache()

    /**
     * Delete dir-cache rows under a given tree-authority whose parentDocId is either
     * exactly [rootDocId] (the granted root itself) or falls inside the docId range
     * `[rangeLow, rangeHigh]` (descendants under the root, where [rangeLow] = `rootDocId/`
     * and [rangeHigh] = `rootDocId + '0'`). Used by the per-tree revoke path to drop
     * stale dir-mtime entries without touching other granted trees.
     *
     * The range form avoids the LIKE-prefix sibling overmatch: a naked
     * `parentDocId LIKE 'primary:Music' || '%'` would also match `primary:Music2/...`
     * because LIKE has no delimiter. BETWEEN with `/` (0x2F) and `0` (0x30) bounds the
     * subtree cleanly; the exact-rootDocId arm catches files directly under the root.
     */
    @Query(
        "DELETE FROM filesystem_dir_cache " +
            "WHERE treeAuthority = :treeAuthority " +
            "AND (parentDocId = :rootDocId OR parentDocId BETWEEN :rangeLow AND :rangeHigh)"
    )
    suspend fun deleteScanDirCacheByTreePrefix(
        treeAuthority: String,
        rootDocId: String,
        rangeLow: String,
        rangeHigh: String,
    )


    /**
     * Delete all SOURCE_FILESYSTEM rows for a given [treeAuthority].
     *
     * Authority-wide sweep used when the last grant for an
     * opaque-token authority is revoked. Opaque-ID providers (treeAuthority NOT in
     * [SafConstants.HIERARCHICAL_DOCID_AUTHORITIES]) do not expose path-structured
     * docIds, so descendant rows cannot be bounded by the rootDocId string-prefix
     * BETWEEN predicate. When no peer grant remains on the authority, the next
     * syncFilesystem() call early-returns on roots.isEmpty() and the stale-delete
     * pass never fires — orphan rows would persist forever. This sweep fires in that
     * window and clears all rows under the authority unconditionally.
     */
    @Query("DELETE FROM songs WHERE sourceType = 1 AND treeAuthority = :treeAuthority")
    suspend fun deleteByTreeAuthority(treeAuthority: String)

    /**
     * Delete all filesystem_dir_cache rows for a given [treeAuthority].
     *
     * Pair to [deleteByTreeAuthority] — ensures the dir-mtime
     * cache is also cleared on last-grant revoke for an opaque-token authority so no
     * stale cache entries survive to confuse a future re-grant walk.
     */
    @Query("DELETE FROM filesystem_dir_cache WHERE treeAuthority = :treeAuthority")
    suspend fun deleteScanDirCacheByTreeAuthority(treeAuthority: String)

    /**
     * Atomically delete all songs + dir-cache rows for a given [treeAuthority].
     *
     * Atomic two-table delete prevents cancellation-mid-cascade
     * leaving dir-cache rows under a now-empty authority. Used by the last-grant revoke arm for
     * non-hierarchical (opaque-token) authorities where the authority-wide sweep must be atomic.
     */
    @Transaction
    suspend fun deleteAuthorityCascade(treeAuthority: String) {
        deleteByTreeAuthority(treeAuthority)
        deleteScanDirCacheByTreeAuthority(treeAuthority)
    }

    /**
     * Delete SAF-discovered rows whose parentDocId is either exactly [rootDocId] (files
     * stored directly under the granted root) or falls inside the docId range
     * `[rangeLow, rangeHigh]` (descendants of the root) for the given [treeAuthority].
     *
     * Used by the per-tree-revoke / per-subtree-prune passes to drop rows under a
     * specific subtree without enumerating their ids. Caller picks [rangeLow] /
     * [rangeHigh] so they bracket descendants of [rootDocId] — typically
     * `rangeLow = rootDocId + '/'` (0x2F) and `rangeHigh = rootDocId + '0'` (0x30),
     * giving a single-byte upper bound. Scoped to `sourceType = 1` (SOURCE_FILESYSTEM)
     * to keep MS-side rows untouched.
     *
     * Exact-rootDocId arm is load-bearing: SafFilesystemScanner records files directly
     * inside the granted root with `parentDocId = rootDocId` (no `/` suffix), so
     * BETWEEN-only would leave those rows orphaned after revoke. LIKE-prefix-only
     * over-matches sibling docIds (`primary:Music` also matches `primary:Music2/...`).
     * The OR form gets both invariants.
     */
    @Query(
        "DELETE FROM songs WHERE sourceType = 1 AND treeAuthority = :treeAuthority " +
            "AND (parentDocId = :rootDocId OR parentDocId BETWEEN :rangeLow AND :rangeHigh)"
    )
    suspend fun deleteByTreeAndPrefix(
        treeAuthority: String,
        rootDocId: String,
        rangeLow: String,
        rangeHigh: String,
    )

    /**
     * Heal-on-rescan for previously-admitted
     * playlist rows. Deletes SOURCE_FILESYSTEM rows whose persisted [mimeType]
     * lives in [playlistMimes] OR whose [fileName] ends with `.<ext>` (case-
     * insensitive, last-dot-anchored) for any `ext` in [playlistExtensions].
     *
     * Invoked every `LibrarySyncManager.syncFilesystem` before the dir-key
     * stale-delete pass; idempotent steady-state because the SAF
     * admission gate refuses these rows before ScanItem construction.
     *
     * **Symmetric with walker semantics.** The SQL must not use
     * `SUBSTR(fileName, INSTR(fileName, '.') + 1)`, which extracts the
     * substring after the *first* `.`, asymmetric with the walker's
     * `displayName.substringAfterLast('.', "")`. For `archive.tar.m3u` that
     * form yields `tar.m3u`, leaving the row unhealed by the extension
     * predicate when its MIME was also non-playlist. This query uses
     * per-extension `LIKE '%.<ext>'` patterns, which match the *last* `.`
     * exactly the way the walker does — both refuse and cleanup agree
     * on multi-dot filenames.
     *
     * Returns total rows deleted across all predicate matches. The
     * `@Transaction` bracket ensures the MIME pass + per-extension passes
     * commit as one logical unit; counts are not double-counted because each
     * row matched by an earlier pass is gone by the time the later pass runs.
     */
    @Transaction
    suspend fun deletePlaylistContamination(
        playlistMimes: Set<String>,
        playlistExtensions: Set<String>,
    ): Int {
        var deleted = deletePlaylistRowsByMime(playlistMimes)
        for (ext in playlistExtensions) {
            deleted += deletePlaylistRowsBySuffix("%.${ext.lowercase()}")
        }
        return deleted
    }

    @Query("""
        DELETE FROM songs
        WHERE sourceType = ${SongEntity.SOURCE_FILESYSTEM}
          AND mimeType IN (:playlistMimes)
    """)
    suspend fun deletePlaylistRowsByMime(playlistMimes: Set<String>): Int

    /**
     * Helper for [deletePlaylistContamination]. [suffixPattern] should be of the
     * form `%.<ext>` (lowercase) — matches any `fileName` ending in `.<ext>`
     * after lower-casing, mirroring the walker's `substringAfterLast('.')`
     * semantics symmetrically on multi-dot filenames.
     */
    @Query("""
        DELETE FROM songs
        WHERE sourceType = ${SongEntity.SOURCE_FILESYSTEM}
          AND LOWER(fileName) LIKE :suffixPattern ESCAPE '\'
    """)
    suspend fun deletePlaylistRowsBySuffix(suffixPattern: String): Int


    /**
     * Total song count across all source types.
     * Used by [com.voxmachinaaudio.player.data.sanctum.SanctumWriter]'s
     * `recordLibraryScan` to land the `axis='library_scan_total'` row on the
     * `sanctum_events` spine at scan completion (lifetime-max derived via
     * `MAX(intValue)` on the read side).
     */
    @Query("SELECT COUNT(*) FROM songs")
    suspend fun countAll(): Long

    /**
     * Count of songs the library classifies as lossless or uncompressed — the same
     * [CodecClass] the Lossless/Lossy filter reads, so the Sanctum ratio and the filter cannot
     * disagree about a row.
     *
     * One grouped read ([losslessCensusRows]: one row per distinct
     * `(mimeType, codec, compressionType)`) folded through [codecClassOf], the derivation the
     * three `toSong` mappers call: a group counts when its class is
     * [CodecClass.LOSSLESS] or [CodecClass.UNCOMPRESSED]. DSD rows count through the DSD union
     * inside [codecClassOf]; a row with no stored codec counts by its MIME alone. A SQL MIME
     * list is not used because it drifts from the oracle (it would hold no APE or AIFF).
     *
     * Used by the Sanctum lifetime-max-lossless-ratio counter.
     */
    suspend fun countLossless(): Long =
        losslessCensusRows()
            .filter { isLosslessClass(codecClassOf(it.mimeType, it.codec, it.compressionType)) }
            .sumOf { it.rowCount }

    /**
     * The grouped read behind [countLossless]: one row per distinct
     * `(mimeType, codec, compressionType)` with its row count. Read by [countLossless] only.
     */
    @Query("SELECT mimeType, codec, compressionType, COUNT(*) AS rowCount FROM songs GROUP BY mimeType, codec, compressionType")
    suspend fun losslessCensusRows(): List<CodecCensusRow>

    /** One group of [losslessCensusRows]. */
    data class CodecCensusRow(
        val mimeType: String?,
        val codec: String?,
        val compressionType: String?,
        val rowCount: Long,
    )

    /**
     * Count of songs classified as DSD (DSF/DFF MIMEs plus WavPack-DSD, DST-compressed, and
     * uncompressed-DSDIFF compressionType 4CCs). Matches
     * Kotlin `Song.isDsd` on every persisted row, including rows with mixed-case OEM MIMEs
     * (e.g. `Audio/DSF`). `LOWER(mimeType)` on the IN predicate mirrors the
     * `mimeType?.lowercase() in DSD_MIME_TYPES` check in [SongEntity.toSong].
     *
     * Used by the Sanctum lifetime-max-DSD-ratio counter.
     */
    @Query("""
        SELECT COUNT(*) FROM songs
        WHERE LOWER(mimeType) IN ('audio/dsf','application/dsf','audio/x-dsf',
                                  'audio/dff','application/dff','audio/x-dff',
                                  'audio/dsd','audio/x-dsd')
           OR compressionType = 'WVDSD'
           OR TRIM(compressionType) = 'DST'
           OR TRIM(compressionType) = 'DSD'
    """)
    suspend fun countDsd(): Long


    /**
     * Returns the [SongEntity] with the given primary-key [id], or null if it does not exist.
     *
     * Used by [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel] Refrain logic to
     * resolve a track's `trackId` (stored in `track_play_counts`) back to its original-cased
     * title and artist for display.
     */
    @Query("SELECT * FROM songs WHERE id = :id LIMIT 1")
    suspend fun findSongById(id: Long): SongEntity?

    /**
     * Charta-scoped per-track provenance read.
     *
     * Narrow sibling of [SongListRow] — do NOT use from library / sort / facet /
     * dedup / playlist / UI-list code paths; consumed ONLY by the Pressing Sheet.
     *
     * Suspend one-shot, NOT a `Flow` — called once per now-playing track id from a
     * `produceState` inside the Charta composable (carrier-atomicity contract),
     * mirroring [findSongById]'s nullable-on-absent shape: track-absent / row-pruned
     * returns null, which the Charta carrier treats as "no rows" (honest absence).
     *
     * [ChartaProvenance.id] is projected alongside the six provenance fields so the
     * Charta's render-time guard can synchronously confirm the carrier matches the
     * currently-displayed song before rendering any row — closing the stale-provenance
     * frame-race a `produceState` carrier is otherwise exposed to across a rapid
     * track-skip.
     */
    @Query(
        "SELECT id, albumMedia, albumVersion, albumCatalogNumber, composer, recordLabel, albumBarcode, " +
            "genre, isrc, style, country, producer, engineer, mixer, releaseDate " +
            "FROM songs WHERE id = :id LIMIT 1"
    )
    suspend fun chartaProvenance(id: Long): ChartaProvenance?

    /**
     * Charta-scoped per-track back-cover read.
     *
     * Narrow sibling of [SongListRow] — do NOT use from library / sort / facet /
     * dedup / playlist / UI-list code paths; consumed ONLY by
     * [com.voxmachinaaudio.player.ui.components.VersoPanel].
     *
     * Suspend one-shot, NOT a `Flow` — same discipline as [chartaProvenance], called once
     * per now-playing track id from a `produceState` inside `NowPlayingScreen.ChartaReveal`'s
     * call site, keyed off the same `queueSnapshot?.currentTrack?.id` carrier
     * [chartaProvenance] uses.
     *
     * [VersoCarrier.id] is projected alongside [SongEntity.embeddedArtPathBack] so
     * [VersoPanel]'s render-time guard can synchronously confirm the carrier matches the
     * currently-displayed song before rendering — closing the wrong-album stale-frame
     * race the same way [chartaProvenance] does.
     */
    @Query("SELECT id, embeddedArtPathBack FROM songs WHERE id = :id LIMIT 1")
    suspend fun versoCarrier(id: Long): VersoCarrier?

    /**
     * Charta-scoped ALBUM-level provenance read.
     *
     * Album-keyed sibling of [chartaProvenance]. Returns one [AlbumChartaProvenanceRow] per
     * track sharing [albumId] — **no `LIMIT`**: the caller's reducer
     * ([com.voxmachinaaudio.player.ui.screens.unanimousOrNull]) must see every track's
     * value to distinguish "unanimous" from "conflicting" from "some tracks untagged"; a
     * `LIMIT 1` would let one arbitrary track stand in for the whole album — the exact
     * representative-track fabrication the fracture doctrine forbids.
     *
     * Do NOT use from library / sort / facet / dedup / playlist / UI-list code paths —
     * narrow sibling alongside [chartaProvenance]. Consumed ONLY by
     * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.albumChartaProvenance],
     * itself Charta-only, called from a `produceState` keyed on the album's id.
     *
     * Suspend one-shot, NOT a `Flow` — same discipline as [chartaProvenance]. No per-track id
     * is projected (unlike [ChartaProvenance]): the album page is static, so there is no
     * async track-skip race to guard against here.
     */
    @Query(
        "SELECT albumMbid, albumMedia, albumVersion, albumCatalogNumber, recordLabel, albumBarcode, " +
            "genre, style, country, producer, engineer, mixer, releaseDate " +
            "FROM songs WHERE albumId = :albumId"
    )
    suspend fun albumChartaProvenance(albumId: Long): List<AlbumChartaProvenanceRow>

    /**
     * Returns the first [SongEntity] whose album field, when lower-cased and trimmed,
     * matches [normalizedAlbumId].
     *
     * Used by [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel] to resolve
     * an album normalized-id (stored in `album_play_counts.albumId`) back to the
     * original-cased album title and artist for Refrain display.
     *
     * Returns null if no song with a matching album exists (library pruned or row not yet ingested).
     */
    @Query("SELECT * FROM songs WHERE LOWER(TRIM(album)) = :normalizedAlbumId LIMIT 1")
    suspend fun findFirstSongByNormalizedAlbum(normalizedAlbumId: String): SongEntity?

    /**
     * Returns the first [SongEntity] whose artist field, when lower-cased and trimmed,
     * matches [normalizedArtistId].
     *
     * Used by [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel] to resolve
     * an artist normalized-id (stored in `artist_play_counts.artistId`) back to the
     * original-cased artist name for Refrain display.
     *
     * Returns null if no song with a matching artist exists.
     */
    @Query("SELECT * FROM songs WHERE LOWER(TRIM(artist)) = :normalizedArtistId LIMIT 1")
    suspend fun findFirstSongByNormalizedArtist(normalizedArtistId: String): SongEntity?

    /**
     * Returns the first [SongEntity] whose `albumId` matches [albumId].
     *
     * Used by [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel] Refrain
     * resolution to map an `albumId` carried on a `sanctum_events` `axis='session'`
     * row (denormalized from [SongEntity.albumId] at session-open) back to the
     * original-cased album title and artist. Returns null if the album was pruned
     * (library deleted between play and Refrain render) — refrain entry is dropped
     * via `mapNotNull`, matching the other reverse-lookups' degradation posture.
     */
    @Query("SELECT * FROM songs WHERE albumId = :albumId LIMIT 1")
    suspend fun findFirstSongByAlbumId(albumId: Long): SongEntity?

    /**
     * Narrow projection of live MediaStore songs that carry an album-art URI —
     * `(albumArtUri, albumId)`. Powers the historical
     * Refrain recovery: MediaStore rows retain the pre-re-key OS album id inside
     * `albumArtUri` (`content://media/external/audio/albumart/<osId>`, written at
     * `LibrarySyncManager.kt:6013`), while the `albumId` column now holds the negative
     * synthetic id. [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel]
     * parses the trailing osId and builds `osId -> currentSyntheticAlbumId`, remapping a
     * frozen POSITIVE OS albumId on a `sanctum_events` row onto the album's current
     * synthetic group so historical plays merge instead of orphaning.
     *
     * Scoped to `albumart/%` URIs (SAF rows carry no OS album-art URI and are correctly
     * excluded — a SAF album re-keys negative→negative with no OS id to remap; that
     * remains the originally-accepted retagged-edition loss). Cardinality is the live
     * MS library size; callers dedupe to at most one entry per osId.
     *
     * **Deterministic order.** On a split edge
     * (one OS id now spanning several current synthetic `albumId`s — a retagged edition),
     * the caller's `.toMap()` last-wins collapse would otherwise depend on SQLite's scan
     * order. The drained list is sorted by `albumId` (stable): within an osId the HIGHEST
     * `albumId` is the last row seen and wins the slot, so the same edition wins on every
     * render regardless of physical row layout. (Which edition wins is not truth-bearing:
     * pre-split frozen history cannot disambiguate editions, so it deterministically
     * attributes to one; this only makes the choice stable, not "correct".)
     *
     * Read as [albumArtUriToAlbumIdPage] pages in `id` order ([drainKeyset]), then sorted.
     */
    suspend fun albumArtUriToAlbumId(): List<AlbumArtUriAlbumIdRow> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> albumArtUriToAlbumIdPage(afterId, limit) }
            .map { it.row }
            .sortedBy { it.albumId }

    /** One bounded page of [albumArtUriToAlbumId]: the `albumart/%` rows after [afterId], in `id` order. */
    @Query(
        "SELECT id, albumArtUri AS albumArtUri, albumId AS albumId FROM songs " +
            "WHERE albumArtUri LIKE 'content://media/external/audio/albumart/%' " +
            "AND id > :afterId ORDER BY id LIMIT :limit"
    )
    suspend fun albumArtUriToAlbumIdPage(afterId: Long, limit: Int): List<AlbumArtUriAlbumIdPageRow>


    /**
     * Narrow projection for the tag enrichment pass.
     *
     * Carries exactly the columns [LibrarySyncManager.enrichTagsParallel] needs to:
     *  - open the file (uri, fileName, mimeType)
     *  - invoke [com.voxmachinaaudio.player.data.MediaAnnalist.extractTagsOnly]
     *  - populate [TagEnrichmentUpdate] for the batched write-back
     *
     * Heap-bounded by the candidate-row count (typically much smaller than the full
     * library). Not a full [SongEntity] projection — callers MUST NOT use this for
     * purposes other than the enrichment pass.
     */
    data class TagEnrichmentCandidate(
        val id: Long,
        // ALL TWELVE fields are LOAD-BEARING, split across two roles:
        // — `uri`, `fileName`, `mimeType`, `artist`: `enrichTagsParallel` opens the file via
        //   `uri`, dispatches the format extractor on `fileName` + `mimeType`, and the
        //   first-clause predicate uses `artist` as the fallback-equality sibling.
        // — `composer`, `compilation`, `bpm`, `initialKey`: cascade fallback sources.
        //   When the extractor witness returns null on these axes (genuine "nothing to say"),
        //   `enrichTagsParallel` falls through to the candidate's MS-seeded value rather
        //   than clobbering with null.
        // — `albumArtist`, `genre`: WHOLESALE-WRITE target axes, NOT cascade fallback sources.
        //   `WatermarkSentinels.{albumArtist,genre}OrNull` and `PlaceholderSentinels.
        //   albumArtistOrNull` treat null as a censoring act at the decoder boundary;
        //   `enrichTagsParallel` honors that censoring by writing the extractor's null
        //   verbatim, intentionally clobbering any MS-seeded watermark/placeholder string.
        val uri: String,
        val fileName: String,
        val mimeType: String?,
        val artist: String,
        val albumArtist: String?,
        val dateModified: Long,
        // Five tag axes appended at tail. These five fields' roles in
        // `enrichTagsParallel` split TWO ways:
        // — `genre`: WHOLESALE-WRITE target (WatermarkSentinels.genreOrNull censoring).
        // — `composer`, `compilation`, `bpm`, `initialKey`: cascade fallback sources
        //   (no decoder-boundary censoring sentinel covers these four axes).
        val genre: String?,
        val composer: String?,
        val compilation: Boolean?,
        val bpm: Int?,
        val initialKey: String?,
        // The stored codec, the cascade fallback for the
        // codec write: `enrichTagsParallel` writes `result.codec ?: candidate.codec`, so a
        // failed or reader-less read never erases a codec a scan already found.
        val codec: String? = null,
    )

    /**
     * All rows the tag enrichment pass should visit.
     *
     * **Core predicate** (the query carries further `IS NULL` arms, listed below):
     * ```sql
     * (lastEnrichedDateModified IS NULL
     *   OR lastEnrichedDateModified != dateModified)
     * AND
     * (albumArtist IS NULL
     *   OR TRIM(LOWER(albumArtist)) = TRIM(LOWER(artist))
     *   OR genre IS NULL
     *   OR composer IS NULL
     *   OR compilation IS NULL
     *   OR bpm IS NULL
     *   OR initialKey IS NULL)
     * ```
     *
     * The seven-arm tag-axis clause AND-ed with the sentinel gate yields the
     * candidate set:
     * - **Sentinel gate (first top-level clause):** the `dateModified`-gated
     *   idempotency marker. First visit always fires (`IS NULL`). Subsequent syncs
     *   on an unchanged file are no-ops (`lastEnrichedDateModified = dateModified`).
     *   A file re-tag bumps `dateModified`, which satisfies `!= dateModified` and
     *   re-fires the pass. Prevents perpetual re-walk on Samsung-echo rows
     *   that the sibling-equality arm otherwise selects every sync.
     * - **Tag-axis clause (second top-level clause, seven arms):**
     *   - `albumArtist IS NULL` — catches rows with no album-artist tag at all.
     *   - `TRIM(LOWER(albumArtist)) = TRIM(LOWER(artist))` — the
     *     sibling-equality arm. Catches Samsung-echo rows where the MediaStore has
     *     echoed the per-track artist into the album-artist field (OEM behaviour on
     *     files whose Vorbis `ALBUMARTIST` is absent).
     *   - Five tag-axis null arms: `genre`/`composer`/`compilation`/
     *     `bpm`/`initialKey` `IS NULL` — re-walk when any of the five Rediscovery
     *     axes is missing. Atomic-five-axis discipline: the predicate +
     *     the [TagEnrichmentCandidate] projection + [TagEnrichmentUpdate] +
     *     [updateTagEnrichmentSync] all widen in lockstep.
     *
     * **Sibling-equality arm and sentinel gate:** widening the tag axes must keep the
     * sibling-equality arm. The sentinel gate prevents perpetual re-walk; the
     * cost is per-edit (file `dateModified` bumps), not per-sync.
     *
     * **Projection fields:** the five tag axes are appended to the seven base fields. The four
     * load-bearing non-tag columns (`uri`, `fileName`, `mimeType`, `artist`) are
     * retained — `enrichTagsParallel` reads them to open the file and dispatch the
     * format extractor, and the sibling-equality arm reads `artist`.
     *
     * **ASCII-only `LOWER()` limitation:**
     * SQLite's built-in `LOWER()` lowercases only ASCII A–Z (codepoints
     * 65–90). Non-ASCII case divergence — e.g., artist field `"İbrahim Tatlıses"`
     * (Turkish capital İ at U+0130) vs. albumArtist field `"ibrahim tatlıses"`
     * (MS-supplied lowercase) — will NOT match this predicate's sibling-equality arm.
     * Failure mode: silent under-fire (row not re-extracted on the Samsung-echo arm;
     * the other six arms still apply). No incorrect data is written; the row simply
     * remains un-enriched on this one arm. Cohort risk on the target library profile
     * (FLAC-heavy, Latin-script-dominant) is low. A future change could escalate to
     * ICU-backed normalisation if field evidence warrants. This KDoc is the mandatory
     * mitigation for the limitation.
     *
     * **Additional `IS NULL` arms** appended to the tag-axis clause as columns were added:
     * `albumMbid`/`albumMedia`/`albumVersion`/`albumCatalogNumber`; then
     * `albumBarcode`/`recordLabel`; then `isrc` plus the six
     * `releaseDate`/`style`/`country`/`producer`/`engineer`/`mixer` columns; then `codec`.
     *
     * **Widening the tag-axis clause alone is NOT sufficient — the sentinel gate (first top-level AND-conjunct) must ALSO fire.**
     * An already-fully-enriched row has `lastEnrichedDateModified == dateModified`
     * (sentinel MATCHED); since the two top-level clauses are `AND`-ed, a matched
     * sentinel excludes the row regardless of how many tag-axis arms would fire. A new
     * `IS NULL` arm is therefore inert for the installed base UNLESS the
     * sentinel is also reset. [AppDatabase.MIGRATION_25_27] performs this reset
     * (`UPDATE songs SET lastEnrichedDateModified = NULL`) in the same migration that
     * adds the four columns — this migration-layer reset, together with the
     * predicate's four new arms, is what actually closes the non-delivery gap. Neither
     * half alone is sufficient; see [AppDatabase.MIGRATION_25_27] KDoc for the full
     * mechanism and the regression test
     * `SongDaoTagEnrichmentPredicateTest.SP_already_enriched_pre_rite_row_...`
     * (constructed with `lastEnrichedDateModified = null`, mirroring the post-migration
     * sentinel-reset state — NOT a sentinel-matched state, which the predicate correctly
     * excludes regardless of tag-axis content).
     *
     * The same two-part mechanism holds for every later widening:
     * - `albumBarcode`/`recordLabel`: [AppDatabase.MIGRATION_29_30] performs
     *   the same unconditional sentinel reset in the same migration body that adds these
     *   two columns; the arms alone are inert against the installed base without it.
     * - `isrc` plus the six new columns `releaseDate`/`style`/`country`/`producer`/`engineer`/`mixer`:
     *   [AppDatabase.addAnsweredWitnessTierBetaSchema] (called from
     *   `MIGRATION_33_34`) performs the same unconditional sentinel reset in the same
     *   migration body that adds the six new columns — this ONE reset also retroactively
     *   activates the `isrc` arm, since `songs.isrc` shipped schema-only, with no earlier
     *   migration resetting the sentinel for that column.
     * - `codec IS NULL`: inside the tag-axis group, so it too is AND-ed with the sentinel
     *   gate: a row whose sentinel matches its `dateModified` is never selected for a missing
     *   codec, and a row whose readers know no codec (MP3, FLAC, Opus) is read once per
     *   `dateModified`, never in a loop. [AppDatabase.MIGRATION_41_42] resets the sentinel in
     *   the migration that adds the column. The projection carries `codec` as the cascade
     *   fallback for the write.
     */
    @Query(
        "SELECT id, uri, fileName, mimeType, artist, albumArtist, dateModified, " +
            "genre, composer, compilation, bpm, initialKey, codec FROM songs " +
            "WHERE (lastEnrichedDateModified IS NULL OR lastEnrichedDateModified != dateModified) " +
            "AND (albumArtist IS NULL " +
            "OR TRIM(LOWER(albumArtist)) = TRIM(LOWER(artist)) " +
            "OR genre IS NULL OR composer IS NULL OR compilation IS NULL " +
            "OR bpm IS NULL OR initialKey IS NULL " +
            "OR albumMbid IS NULL OR albumMedia IS NULL OR albumVersion IS NULL " +
            "OR albumCatalogNumber IS NULL " +
            "OR albumBarcode IS NULL OR recordLabel IS NULL " +
            "OR isrc IS NULL " +
            "OR releaseDate IS NULL OR style IS NULL OR country IS NULL " +
            "OR producer IS NULL OR engineer IS NULL OR mixer IS NULL " +
            "OR codec IS NULL) AND id > :afterId ORDER BY id LIMIT :limit"
    )
    suspend fun tagEnrichmentCandidatesPage(afterId: Long, limit: Int): List<TagEnrichmentCandidate>

    /** [tagEnrichmentCandidatesPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun tagEnrichmentCandidates(): List<TagEnrichmentCandidate> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> tagEnrichmentCandidatesPage(afterId, limit) }

    // Non-suspend inner query used by batchUpdateTagEnrichment @Transaction body.
    // Room does not permit calling suspend functions from a non-suspend @Transaction.
    //
    // Parameters follow TagEnrichmentUpdate positional order; sentinel stays last.
    @Query(
        "UPDATE songs SET albumArtist = :albumArtist, " +
            "genre = :genre, " +
            "composer = :composer, " +
            "compilation = :compilation, " +
            "bpm = :bpm, " +
            "initialKey = :initialKey, " +
            "albumMbid = :albumMbid, " +
            "albumMedia = :albumMedia, " +
            "albumVersion = :albumVersion, " +
            "albumCatalogNumber = :albumCatalogNumber, " +
            "albumBarcode = :albumBarcode, " +
            "recordLabel = :recordLabel, " +
            "isrc = :isrc, " +
            "releaseDate = :releaseDate, " +
            "style = :style, " +
            "country = :country, " +
            "producer = :producer, " +
            "engineer = :engineer, " +
            "mixer = :mixer, " +
            "codec = :codec, " +
            "lastEnrichedDateModified = :lastEnrichedDateModified WHERE id = :songId"
    )
    fun updateTagEnrichmentSync(
        songId: Long,
        albumArtist: String?,
        genre: String?,
        composer: String?,
        compilation: Boolean?,
        bpm: Int?,
        initialKey: String?,
        albumMbid: String?,
        albumMedia: String?,
        albumVersion: String?,
        albumCatalogNumber: String?,
        albumBarcode: String?,
        recordLabel: String?,
        // Appended in the same shape as the columns above; sentinel stays last.
        isrc: String?,
        // Six more columns appended (same shape); sentinel stays last.
        releaseDate: String?,
        style: String?,
        country: String?,
        producer: String?,
        engineer: String?,
        mixer: String?,
        // The cascaded codec (never null over a stored one);
        // sentinel stays last.
        codec: String?,
        lastEnrichedDateModified: Long,
    )

    /**
     * The tag-enrichment write when [TagEnrichmentUpdate.tagsRead] is false: the cascaded
     * codec and the sentinel only; every tag axis stays as stored.
     * Called from [batchUpdateTagEnrichment] only.
     */
    @Query("UPDATE songs SET codec = :codec, lastEnrichedDateModified = :lastEnrichedDateModified WHERE id = :songId")
    fun updateCodecEnrichmentSync(songId: Long, codec: String?, lastEnrichedDateModified: Long)

    /**
     * Batch-write tag-enrichment results inside a single database transaction.
     *
     * Room emits one [allSongs] Flow update per transaction, not per row.
     * Called from [LibrarySyncManager.enrichTagsParallel] in sub-batches of
     * [LibrarySyncManager.TAG_BATCH_SIZE] via a single `@Transaction` per batch.
     *
     * **Atomicity:** the `@Transaction` annotation ensures all six tag
     * axes (`albumArtist`, `genre`, `composer`, `compilation`, `bpm`, `initialKey`) AND
     * `lastEnrichedDateModified` are committed together — seven columns atomically
     * (atomic-five-axis discipline).
     *
     * Per-row atomicity is provided by the single-statement UPDATE itself: SQLite cannot
     * partially apply a `SET col1 = …, col2 = …, …` statement, so either all 7 columns
     * commit for a given row or none do. The `@Transaction` annotation adds **batch-level**
     * atomicity across the N-row sub-batch: a crash mid-batch leaves either all N rows
     * committed or none, preventing partial-batch states where some songs are enriched
     * and others are silently skipped. Together, the contract is: each enrichment pass
     * either lands all 7 columns for every row in the batch, or rolls back to the
     * pre-batch state for the entire batch (idempotency preserved).
     *
     * Forward-watch: if `updateTagEnrichmentSync` is ever split into per-field
     * UPDATEs, the per-row atomicity claim depends on the `@Transaction` rather than the
     * single-statement design — re-examine this clause then.
     *
     * Mirrors [batchUpdateArt] at L667 in shape (sub-batch size, non-suspend inner
     * queries, `@Transaction` wrapping).
     */
    @Transaction
    fun batchUpdateTagEnrichment(updates: List<TagEnrichmentUpdate>) {
        for (update in updates) {
            // tagsRead false: only the codec and the sentinel are
            // written; every tag axis stays as stored.
            if (!update.tagsRead) {
                updateCodecEnrichmentSync(update.songId, update.codec, update.lastEnrichedDateModified)
                continue
            }
            updateTagEnrichmentSync(
                songId = update.songId,
                albumArtist = update.albumArtist,
                genre = update.genre,
                composer = update.composer,
                compilation = update.compilation,
                bpm = update.bpm,
                initialKey = update.initialKey,
                albumMbid = update.albumMbid,
                albumMedia = update.albumMedia,
                albumVersion = update.albumVersion,
                albumCatalogNumber = update.albumCatalogNumber,
                albumBarcode = update.albumBarcode,
                recordLabel = update.recordLabel,
                isrc = update.isrc,
                releaseDate = update.releaseDate,
                style = update.style,
                country = update.country,
                producer = update.producer,
                engineer = update.engineer,
                mixer = update.mixer,
                codec = update.codec,
                lastEnrichedDateModified = update.lastEnrichedDateModified,
            )
        }
    }


    /**
     * Narrow projection for the identity-recompute sweep. Carries exactly the
     * columns [com.voxmachinaaudio.player.data.LibrarySyncManager] needs to
     * (a) group rows into (album, identity-artist) cohorts, (b) apply the discriminator
     * cascade (PURE FIVE-TAG, with `albumBarcode` at rank 2 — no year rung, no blank-fill),
     * and (c) recompute [SongEntity.albumId] via [FilesystemScanPolicy.syntheticAlbumId].
     *
     * **No `releaseYear`:** this projection does not carry [SongEntity.releaseYear]. A
     * consistent-year cascade rung was pure downside (never produced a genuine edition split,
     * while churning `albumId` for every consistent-year album), so the column is not
     * carried as dead weight — see
     * [com.voxmachinaaudio.player.data.LibrarySyncManager.recomputeAlbumIdentities]
     * KDoc for the full rationale.
     *
     * `sourceType` is retained (not dead) — carried for potential future per-ingest-path
     * diagnostics on a cohort recompute, cheap to keep, no year-rung-style downside.
     *
     * **`albumBarcode`:** feeds the cascade's rank-2
     * rung (`LibrarySyncManager.resolveTrackDiscriminator`). Adding a field to this data
     * class WITHOUT also widening the [identityRecomputeCandidatesPage] `@Query` SELECT column
     * list is a Room projection-mismatch crash at runtime — both sides must change in the
     * same edit; see that query's KDoc.
     *
     * The result of [identityRecomputeCandidates] is bounded by the completed-cohort row count
     * (only rows belonging to a 100%-enriched (album, identity-artist) cohort are returned), not
     * the full library; the drain holds the rows of every cohort not yet seen unenriched, and only
     * the key of a cohort that has (worst case, every cohort's early rows enriched: the rows of
     * every completed cohort).
     */
    data class IdentityRecomputeCandidate(
        val id: Long,
        val sourceType: Int,
        val album: String,
        val artist: String,
        val albumArtist: String?,
        val albumId: Long,
        val albumMbid: String?,
        val albumBarcode: String?,
        val albumMedia: String?,
        val albumVersion: String?,
        val albumCatalogNumber: String?,
    )

    /**
     * All rows belonging to a (album, identity-artist) cohort that is 100% enriched —
     * every row in the cohort carries a non-null [SongEntity.lastEnrichedDateModified] —
     * feeding [com.voxmachinaaudio.player.data.LibrarySyncManager]'s general
     * identity-recompute sweep.
     *
     * **Identity-artist expression:** `COALESCE(NULLIF(TRIM(albumArtist), ''), artist)` —
     * the SQL mirror of the Kotlin cascade `albumArtist?.takeUnless { it.isBlank() } ?:
     * artist` used everywhere else this codebase computes album identity (see
     * [FilesystemScanPolicy.syntheticAlbumId] KDoc).
     *
     * **Case-blind, trimmed folding:** both the album
     * and the identity-artist expression are wrapped in `TRIM(LOWER(...))` so the composite
     * key groups on the SAME equivalence classes [FilesystemScanPolicy.syntheticAlbumId]
     * hashes (each component `.trim().lowercase(Locale.ROOT)`). Without this fold the group
     * would be BINARY case-sensitive with an untrimmed album, so a case/whitespace-variant
     * cohort (`"Greatest Hits"` / `"GREATEST HITS"`) would fracture into separate cohorts here
     * even though the hash collapses them to ONE `albumId` — a stable album would then
     * spuriously SPLIT post-update (plus a Sanctum orphan). The fold closes that.
     *
     * **Residual SQL-vs-Kotlin normalization gap (documented, deliberately narrow):** the
     * SQL fold matches the hash's equivalence classes as closely as portable SQLite allows,
     * with two known, benign residuals:
     *   - SQLite `TRIM` strips ASCII **spaces only**; the Kotlin `String.trim()` the hash
     *     uses strips ALL Unicode whitespace (tabs, newlines, NBSP, ...). A cohort whose
     *     ONLY difference is a leading/trailing tab/newline (never a space) would still
     *     fracture here. Music-metadata strings are already ingest-trimmed
     *     ([LibrarySyncManager] tag normalization) so a bare tab/newline edge on an
     *     otherwise-identical album is not a field-observed shape; the common case (spaces,
     *     case) is covered.
     *   - SQLite `LOWER` case-folds **ASCII only** by default; `lowercase(Locale.ROOT)`
     *     folds full Unicode. A cohort differing only in the case of a NON-ASCII letter
     *     (`"Sigur RÓS"` vs `"Sigur Rós"`) would still fracture here. Same latent
     *     SQLite-ASCII asymmetry already documented for the sibling `LOWER(TRIM(...))`
     *     reverse-lookup queries; not load-bearing for the
     *     field-evidenced ASCII case-variant this fold cures.
     *   - **Diacritics:** SQLite `LOWER`/`TRIM`
     *     do NOT strip combining marks, but the Kotlin hash folds them via
     *     [com.voxmachinaaudio.player.common.foldForIdentity]. So `"Tiësto"`/`"Tiesto"`
     *     are SEPARATE SQL groups here yet hash to ONE `albumId`. This is exactly the
     *     additive-only-superset shape below: both sub-cohorts are admitted independently
     *     (when each is 100%-enriched) and the authoritative Kotlin fold re-collapses them —
     *     the diacritic axis joins the same self-healing residual as the non-ASCII-case axis.
     *     This residual also covers
     *     [com.voxmachinaaudio.player.data.LibrarySyncManager.recomputeAlbumIdentities]'s
     *     absence-subsumption DECISION, not merely hash assignment: a partial cohort (one
     *     fold-variant SQL sub-group held out by incomplete enrichment) computes its distinct-
     *     discriminator set over only the ADMITTED rows, and can subsume a bare row onto a
     *     discriminator that full cohort information would instead rule a conflict (|D| ≥ 2)
     *     — self-healing via the same deterministic-revert path once the held-out
     *     sub-group enriches and the fold reunifies the cohort.
     * **What the SQL is:**
     * the SQL fold in [identityRecomputeCandidatesPage] is a COARSE, ASCII-only pre-filter over WHICH rows enter the sweep. The
     * Kotlin cohort key in
     * [com.voxmachinaaudio.player.data.LibrarySyncManager.recomputeAlbumIdentities]
     * folds with the full `trim().lowercase(Locale.ROOT)` and is AUTHORITATIVE for final
     * cohort membership and hash assignment. For the HASH-ASSIGNMENT step the SQL's
     * ASCII-only coarseness is purely additive — a superset of candidates is harmless
     * because the Kotlin regroup re-collapses them; there it can only ADMIT an extra cohort,
     * never mis-assign a hash.
     *
     * That "additive-only" guarantee does NOT extend to the completeness GATE (the
     * "every row of the SQL group is enriched" admission step) in one narrow shape: a NON-ASCII
     * case-variant cohort mid-enrichment. Because SQLite `LOWER` folds ASCII only, `"Sigur
     * RÓS"` and `"Sigur Rós"` are SEPARATE SQL groups. If one sub-group is fully enriched
     * and the other is not, the completeness gate can admit the enriched sub-cohort ALONE
     * (its own `COUNT == SUM`), while the full-Unicode Kotlin key considers them one cohort
     * that is NOT yet complete. The admitted sub-cohort re-keys early → a TEMPORARY split
     * from the lagging rows. This is self-healing: on the lagging row's next-sync
     * enrichment its sub-group's gate passes, it is admitted, and the Kotlin fold reunifies
     * both under one `albumId`. So: coarse ASCII pre-filter; a temporary non-ASCII-case
     * split that self-heals; the Kotlin fold authoritative for final membership. No "never
     * mis-merges" absolute is claimed, because for this admission edge it is not true. The
     * split is PINNED by
     * `LibrarySyncManagerCohortSeamRobolectricTest.nonAsciiCaseVariant_...` so it cannot
     * silently worsen; the ASCII case-variant (the field-evidenced shape) resolves to one
     * id end-to-end, also pinned there.
     *
     * **Completeness is derived in Kotlin, from the rows read.** The read is
     * [identityRecomputeCandidatesPage] pages in `id` order, each row carrying the two folded key
     * components below and whether its `lastEnrichedDateModified` is non-null. A cohort is admitted
     * iff every one of its rows read is enriched — the same `COUNT(*) = SUM(enriched)` predicate the
     * former single `GROUP BY ... HAVING` statement computed, now over the rows this one read saw,
     * so the completeness verdict and the rows it admits both derive from the same drained list, which is
     * subject to the drain contract in `KeysetDrain.kt` (a row written or re-keyed mid-drain can be missed or seen twice).
     * A cohort whose first unenriched row is read is dropped to its key alone, so the heap holds
     * the rows of only the cohorts not yet seen incomplete. That is a saving when incomplete cohorts
     * are met early; in the worst case, where every cohort's early rows are enriched, the heap
     * reaches the rows of every cohort that completes, up to the whole library's narrow rows, as
     * the returned list does. The result is in `id` order.
     *
     * **The fold stays in SQL.** Each page computes the key components with the SQLite
     * expressions above (`TRIM(LOWER(album))`, `TRIM(LOWER(COALESCE(NULLIF(TRIM(albumArtist), ''),
     * artist)))`), so the ASCII-only residuals documented above are unchanged; Kotlin only compares
     * the two strings for equality, as the former `GROUP BY` did (binary collation).
     *
     * A permanently-failing row (never gains a non-null `lastEnrichedDateModified`) holds
     * its ENTIRE cohort out of the result forever — the cohort degrades to the
     * collapsed pre-recompute identity (no-regression floor), never thrashes on
     * repeat syncs.
     *
     * **No index added (perf tradeoff):** the read visits every row once, in primary-key order
     * (a keyset range per page, no sort and no temp B-tree); no `(album, albumArtist)` index could
     * shorten that. This runs once per
     * [com.voxmachinaaudio.player.data.LibrarySyncManager.syncFilesystem] call (not
     * per-row, not on a UI-blocking path) and is the same order of magnitude as the
     * already-unindexed full-table [tagEnrichmentCandidates] scan this codebase already
     * ships. The schema is not bumped speculatively.
     */
    suspend fun identityRecomputeCandidates(): List<IdentityRecomputeCandidate> {
        // Cohort key -> its rows so far; null once a row of the cohort was read unenriched.
        val cohorts = HashMap<Pair<String, String>, ArrayList<IdentityRecomputeCandidate>?>()
        forEachKeysetPage(
            SONGS_PAGE_SIZE,
            { it.candidate.id },
            { afterId, limit -> identityRecomputeCandidatesPage(afterId, limit) },
        ) { page ->
            for (row in page) {
                val key = row.cohortAlbum to row.cohortArtist
                if (!row.enriched) {
                    cohorts[key] = null
                } else if (key !in cohorts) {
                    cohorts[key] = arrayListOf(row.candidate)
                } else {
                    cohorts[key]?.add(row.candidate)
                }
            }
        }
        return cohorts.values.filterNotNull().flatten().sortedBy { it.id }
    }

    /**
     * One bounded page of [identityRecomputeCandidates]: every row after [afterId] in `id` order, with
     * the cohort key components (the SQL fold documented there) and the enriched flag.
     */
    @Query(
        "SELECT id, sourceType, album, artist, albumArtist, albumId, " +
            "albumMbid, albumBarcode, albumMedia, albumVersion, albumCatalogNumber, " +
            "TRIM(LOWER(album)) AS cohortAlbum, " +
            "TRIM(LOWER(COALESCE(NULLIF(TRIM(albumArtist), ''), artist))) AS cohortArtist, " +
            "(lastEnrichedDateModified IS NOT NULL) AS enriched " +
            "FROM songs WHERE id > :afterId ORDER BY id LIMIT :limit"
    )
    suspend fun identityRecomputeCandidatesPage(afterId: Long, limit: Int): List<IdentityRecomputePageRow>

    /** [IdentityRecomputeCandidate] with its folded cohort key components and enriched flag. */
    data class IdentityRecomputePageRow(
        @androidx.room.Embedded val candidate: IdentityRecomputeCandidate,
        val cohortAlbum: String,
        val cohortArtist: String,
        val enriched: Boolean,
    )

    // Non-suspend inner query used by batchUpdateAlbumIds @Transaction body. Room does
    // not permit calling suspend functions from a non-suspend @Transaction.
    @Query("UPDATE songs SET albumId = :albumId WHERE id = :songId")
    fun updateAlbumIdSync(songId: Long, albumId: Long)

    /**
     * Batch-write recomputed `albumId`s inside a single database transaction.
     *
     * Room emits one [allSongs] Flow update per transaction, not per row — mirrors
     * [batchUpdateTagEnrichment] in shape. Called from
     * [com.voxmachinaaudio.player.data.LibrarySyncManager.syncFilesystem]'s general
     * identity-recompute sweep. Idempotent: [FilesystemScanPolicy.syntheticAlbumId] is a
     * pure hash of stable inputs, so re-running the sweep against an unchanged cohort
     * recomputes the SAME `albumId` and this write is a no-op in effect (still executes,
     * but changes nothing).
     */
    @Transaction
    suspend fun batchUpdateAlbumIds(updates: Map<Long, Long>) {
        for ((songId, albumId) in updates) {
            updateAlbumIdSync(songId, albumId)
        }
    }

    // Three neighbor queries (played-neighborhood promotion, cascade tier 1)
    // plus the BACKFILL work-list query (measured-exclusion ∩ DSD-exclusion ∩
    // parked-exclusion). All narrow-projected per house idiom — no `SELECT *`.

    /**
     * Every `songId` sharing [albumId] with a just-played track — one arm of the
     * played-neighborhood promotion tier. Narrow
     * `id`-only projection; the ordering cascade only needs membership, never
     * the full row.
     */
    @Query("SELECT id FROM songs WHERE albumId = :albumId")
    suspend fun songIdsByAlbum(albumId: Long): List<Long>

    /**
     * Every `songId` whose artist, folded the same way the house's single
     * fold-key derivation folds it, matches [normalizedArtist] — one arm of
     * the played-neighborhood promotion tier.
     *
     * **Not `COLLATE NOCASE`.** `artist = :artist COLLATE NOCASE` — SQLite's native
     * ASCII case-fold, with NO trim — would diverge from
     * [com.voxmachinaaudio.player.data.MusicRepository.foldKey]
     * (`trim().lowercase(Locale.ROOT)`, the codebase's single fold-key
     * derivation point) on any artist string
     * carrying leading/trailing whitespace: `" Madonna"` and `"Madonna"` are
     * DIFFERENT under `COLLATE NOCASE` equality but the SAME house identity.
     * A neighbor query using a looser identity than the rest of the codebase
     * would silently under-promote (or, if a caller used it as an inclusion
     * test, over-scope) the exact cohort the fold-key exists to normalize.
     *
     * **Predicate mirrors [findFirstSongByNormalizedArtist] verbatim**
     * (`LOWER(TRIM(artist)) = :normalizedArtistId`) — that query's own
     * contract already takes a pre-normalized string and is the house's
     * existing normalized-artist lookup (Sanctum Refrain resolution).
     * `LOWER(TRIM(x))` and `TRIM(LOWER(x))` commute (trimming ASCII
     * whitespace is unaffected by case-folding and vice versa), so this is
     * SQL-side the same fold as [foldKey]'s `trim().lowercase(...)`, modulo
     * one caveat carried forward from [findFirstSongByNormalizedArtist]'s own
     * precedent: SQLite's `LOWER()` is ASCII-only by default (no ICU
     * extension loaded), so it does not case-fold non-ASCII codepoints the
     * way Kotlin's `Locale.ROOT`-aware `lowercase()` does. This is an
     * accepted divergence (the same one
     * [findFirstSongByNormalizedArtist] already lives with for Sanctum
     * Refrain resolution). Non-ASCII artist
     * names fall back to exact-cased matching for this query, same as they
     * already do for the Refrain lookup; a full ICU-aware fold would require
     * a Room custom SQLite function, out of scope for this cascade tier.
     *
     * @param normalizedArtist Pre-folded by the CALLER via `trim().lowercase(Locale.ROOT)`
     *   before calling — this query does NOT fold its parameter, only the stored column,
     *   exactly mirroring [findFirstSongByNormalizedArtist]'s own contract (its parameter is
     *   named `normalizedArtistId` for the same reason).
     *
     *   **DELIBERATE divergence from [foldKey]:**
     *   [com.voxmachinaaudio.player.data.MusicRepository.foldKey] also
     *   NFD-strips combining diacritics (via `foldForIdentity`). This site and
     *   its caller ([com.voxmachinaaudio.player.data.loudness.scan.BackfillOrderingInputAssembler])
     *   deliberately DO NOT adopt that widening: SQLite's `LOWER(TRIM(...))` is ASCII-only and
     *   cannot strip diacritics, so a Kotlin-side diacritic fold would DESYNC from the SQL
     *   column comparison (`foldForIdentity("Tiësto") = "tiesto"` vs SQL `LOWER("Tiësto") =
     *   "tiësto"` → no match). The pair therefore stays on the plain `trim().lowercase(ROOT)`
     *   shape. Cost: a diacritic sibling is not surfaced as a played
     *   neighbor — a minor ordering-hint gap, the same class already accepted for non-ASCII
     *   case. Widening it properly needs a Kotlin-side pre-pass over the SQL result.
     *
     * **Expression-index recipe (documentation only, no schema change).**
     * `LOWER(TRIM(artist))` on the predicate side
     * means SQLite cannot use a plain index on `artist` for this query — a
     * library-wide scan is paid on every call. If this query's call
     * frequency or a library's `songs` row count ever makes that scan cost
     * measurable (no on-device fleet data has shown this yet; a plain
     * `EXPLAIN QUERY PLAN` on a real device is the correct next step before
     * spending a migration on it), the fix is a SQLite expression index:
     * ```sql
     * CREATE INDEX index_songs_lower_trim_artist ON songs(LOWER(TRIM(artist)))
     * ```
     * This is a RECIPE, not a commitment — adding it requires a real Room
     * migration (a new `MIGRATION_x_y` body, a schema version bump at a
     * release tag, and the migration test suite's own
     * additive-column/index conventions), which this KDoc note deliberately
     * does NOT perform. [findFirstSongByNormalizedArtist]
     * shares the identical predicate shape and would benefit from the SAME
     * index if this one ever is added — a single migration should add both,
     * never one without the other, since they express the same fold.
     */
    @Query("SELECT id FROM songs WHERE LOWER(TRIM(artist)) = :normalizedArtist")
    suspend fun songIdsByNormalizedArtist(normalizedArtist: String): List<Long>

    /**
     * Every `songId` sharing [canonicalLocation] with a just-played track — the
     * folder-sibling arm of played-neighborhood promotion (album/
     * artist/folder siblings). [canonicalLocation] carries a non-unique index
     * via the composite `(canonicalLocation, fileName)` unique index on
     * [SongEntity] — the leading column still serves a range scan for this
     * equality predicate.
     */
    @Query("SELECT id FROM songs WHERE canonicalLocation = :canonicalLocation")
    suspend fun songIdsByCanonicalLocation(canonicalLocation: String): List<Long>

    /**
     * BACKFILL work-list candidates: every song **not yet measured** (no
     * matching row in `loudness_measurements`) and **not parked** (a
     * `loudness_scan_failures` row with `parked = 1`;
     * excluded from the work list AND the progress denominator by
     * the same predicate, never merely skipped-and-recounted).
     *
     * **DSD rows are CANDIDATES.** MIME-DSD rows are not excluded: a permanently
     * DSD-blind BACKFILL would be a de facto deferral, and the progress denominator
     * counts DSD as measurable, so the
     * bar could never accurately reach 100% for a DSD-holding library if
     * this predicate silently withheld those rows. Both DSD cohorts —
     * MIME-keyed ([SongEntity.DSD_MIME_TYPES]) and compressionType-keyed
     * WavPack-DSD ([SongEntity.DSD_COMPRESSION_TYPES], `mimeType` never
     * DSD-shaped) — are included here. Ordering (DSD last) is applied
     * Kotlin-side by [BackfillOrderingCascade]'s [BackfillOrderingCascade.Tier.DSD_LAST]
     * tier, not by this query — mirrors the house shape of
     * "SQL derives the eligible set, Kotlin applies the tier cascade"
     * ([BackfillOrderingCascade] class KDoc). Once ordered, a DSD row is
     * measured under the same rules as every other track.
     *
     * [mimeType] is projected so [BackfillCandidateRow.isDsd] can determine MIME-keyed
     * DSD membership Kotlin-side, mirroring [BackfillCandidateRow.isWavPackDsd]'s
     * `compressionType`-keyed shape exactly.
     *
     * Narrow projection ([BackfillCandidateRow]) — id + the cheapest-first cost
     * inputs ([BackfillCandidateRow.durationMs], [BackfillCandidateRow.bitDepth],
     * [BackfillCandidateRow.sampleRate]) + [BackfillCandidateRow.mimeType] +
     * [BackfillCandidateRow.compressionType] (the two DSD-cohort discriminator
     * keys) + the played-neighborhood promotion join keys ([BackfillCandidateRow.albumId],
     * [BackfillCandidateRow.artist], [BackfillCandidateRow.canonicalLocation]) —
     * exactly what [BackfillOrderingCascade] and its caller need and nothing
     * else (no title, no uri; those are re-read from `songs` at decode time
     * by the worker, same shape as [QueueDomainScanner.measureOne]'s own
     * `songDao.findSongById` re-read). Unordered — [BackfillOrderingCascade]
     * applies the full tier cascade in Kotlin over this candidate set,
     * mirroring the house's batched-fetch-then-side-effect-free-resolve shape
     * ([LoudnessAnchor], `SanctumEventDao`/`resolveSongRefrainGroups`).
     *
     * **Derived, never latched.** No cursor, no "already considered"
     * marker beyond the measured/parked exclusions themselves — a fresh call
     * always reflects the CURRENT library ∩ store ∩ failure-ledger state, so a
     * BACKFILL pass interrupted at any point simply re-derives an equivalent
     * (monotonically shrinking, as measurements/parks accumulate) list on its
     * next slice.
     */
    @Query(
        "SELECT songs.id AS id, songs.durationMs AS durationMs, " +
            "songs.bitDepth AS bitDepth, songs.sampleRate AS sampleRate, " +
            "songs.albumId AS albumId, songs.artist AS artist, " +
            "songs.canonicalLocation AS canonicalLocation, " +
            "songs.mimeType AS mimeType, " +
            "songs.compressionType AS compressionType " +
            BACKFILL_CANDIDATE_FROM_JOINS +
            "WHERE lm.songId IS NULL " +
            "AND (lsf.parked IS NULL OR lsf.parked = 0) AND songs.id > :afterId ORDER BY songs.id LIMIT :limit"
    )
    suspend fun backfillCandidatesPage(afterId: Long, limit: Int): List<BackfillCandidateRow>

    /** [backfillCandidatesPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun backfillCandidates(): List<BackfillCandidateRow> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> backfillCandidatesPage(afterId, limit) }

    /**
     * The BACKFILL stale-measurement lane.
     * The sibling of [backfillCandidates] that
     * [backfillCandidates] structurally cannot see: songs that HAVE a
     * `loudness_measurements` row, measured before [cutoffMs] (the caller
     * passes [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS],
     * the de facto true-peak algorithm version), whose stored `truePeakDbtp`
     * is therefore a sample peak. Same projection, same parked exclusion;
     * the worker re-measures each and overwrites the row in place.
     *
     * A standing predicate like its sibling (derived, never
     * latched) — it shrinks as rows are re-measured with a post-cutoff
     * `measuredAtMs`, and re-grows only if a pre-cutoff archive is restored
     * (`LoudnessArchiveIo` keeps the archive's own `measuredAtMs`).
     */
    @Query(
        "SELECT songs.id AS id, songs.durationMs AS durationMs, " +
            "songs.bitDepth AS bitDepth, songs.sampleRate AS sampleRate, " +
            "songs.albumId AS albumId, songs.artist AS artist, " +
            "songs.canonicalLocation AS canonicalLocation, " +
            "songs.mimeType AS mimeType, " +
            "songs.compressionType AS compressionType " +
            STALE_LANE_FROM_JOINS +
            STALE_TRUE_PEAK_WHERE +
            " AND songs.id > :afterId ORDER BY songs.id LIMIT :limit"
    )
    suspend fun staleTruePeakCandidatesPage(cutoffMs: Long, afterId: Long, limit: Int): List<BackfillCandidateRow>

    /** [staleTruePeakCandidatesPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun staleTruePeakCandidates(cutoffMs: Long): List<BackfillCandidateRow> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> staleTruePeakCandidatesPage(cutoffMs, afterId, limit) }

    /**
     * The COUNT twin of [staleTruePeakCandidates], the same joins and predicate.
     * The shared loudness-coverage producer counts it as remaining work, so a library with a stale lane never reads "all measured".
     */
    @Query("SELECT COUNT(*) " + STALE_LANE_FROM_JOINS + STALE_TRUE_PEAK_WHERE)
    suspend fun countStaleTruePeak(cutoffMs: Long): Int

    /**
     * The BACKFILL lane for rows without the low-band scan scalars: songs
     * that HAVE a `loudness_measurements` row whose `lowPeakDbtp` is NULL, or that has a gated block
     * (`lowCornerHz`) but no shelf ratio (`shelfLoudnessCross`), or whose corner is an admissible one (the SQL
     * list below is `TemperedConstants.ADMISSIBLE_CORNERS_HZ`, 50, 63, 80, 100) with no `sourceEnvelopePeakDbtp`
     * (a row from before the divider, e.g. an old archive's) or no `scanSampleRateHz` (the scan's rate, tier 2's rate-term key),
     * or with no `upperPeakDbtp` where the scan's rate puts Nyquist above 3 kHz (a null rate counts)
     * ([com.voxmachinaaudio.player.data.loudness.lowBandScalarsAbsent], the same predicate). Same
     * projection, same parked exclusion as [staleTruePeakCandidates]; the worker re-measures each once and
     * overwrites the row in place. A standing predicate: it shrinks as rows are measured, and re-grows
     * only when a writer that cannot measure the scalars has nothing to preserve. A song in another stale lane is
     * in this one too; the caller de-duplicates by id.
     */
    @Query(
        "SELECT songs.id AS id, songs.durationMs AS durationMs, " +
            "songs.bitDepth AS bitDepth, songs.sampleRate AS sampleRate, " +
            "songs.albumId AS albumId, songs.artist AS artist, " +
            "songs.canonicalLocation AS canonicalLocation, " +
            "songs.mimeType AS mimeType, " +
            "songs.compressionType AS compressionType " +
            STALE_LANE_FROM_JOINS +
            LOW_BAND_UNMEASURED_WHERE +
            " AND songs.id > :afterId ORDER BY songs.id LIMIT :limit"
    )
    suspend fun lowBandUnmeasuredCandidatesPage(afterId: Long, limit: Int): List<BackfillCandidateRow>

    /** [lowBandUnmeasuredCandidatesPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun lowBandUnmeasuredCandidates(): List<BackfillCandidateRow> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> lowBandUnmeasuredCandidatesPage(afterId, limit) }

    /**
     * The COUNT twin of [lowBandUnmeasuredCandidates], the same joins and predicate (one
     * shared constant), so "N of M ready" counts exactly what the worker will re-measure.
     */
    @Query("SELECT COUNT(*) " + STALE_LANE_FROM_JOINS + LOW_BAND_UNMEASURED_WHERE)
    suspend fun countLowBandUnmeasured(): Int

    /**
     * The READY rows, counted directly: measured, carrying the low-band scalars (the negation
     * of [lowBandUnmeasuredCandidates]'s predicate), whether or not retry-parked. The tab's "N of M ready" reads this, never a
     * subtraction from the measured count.
     */
    @Query("SELECT COUNT(*) " + STALE_LANE_FROM_JOINS + LOW_BAND_READY_WHERE)
    suspend fun countLowBandReady(): Int

    /**
     * The BACKFILL lane for rows whose tempo was never tried (`tempoGrid` NULL,
     * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity.lacksTempo]). Same projection, same parked
     * exclusion; read only while tempo is wanted. The worker writes the column on every such pass, a grid with no beat
     * for a track with no tempo, so each row leaves the lane once.
     */
    @Query(
        "SELECT songs.id AS id, songs.durationMs AS durationMs, " +
            "songs.bitDepth AS bitDepth, songs.sampleRate AS sampleRate, " +
            "songs.albumId AS albumId, songs.artist AS artist, " +
            "songs.canonicalLocation AS canonicalLocation, " +
            "songs.mimeType AS mimeType, " +
            "songs.compressionType AS compressionType " +
            STALE_LANE_FROM_JOINS +
            TEMPO_UNMEASURED_WHERE +
            " AND songs.id > :afterId ORDER BY songs.id LIMIT :limit"
    )
    suspend fun tempoUnmeasuredCandidatesPage(afterId: Long, limit: Int): List<BackfillCandidateRow>

    /** [tempoUnmeasuredCandidatesPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun tempoUnmeasuredCandidates(): List<BackfillCandidateRow> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit -> tempoUnmeasuredCandidatesPage(afterId, limit) }

    /** The COUNT twin of [tempoUnmeasuredCandidates], the same joins and predicate. */
    @Query("SELECT COUNT(*) " + STALE_LANE_FROM_JOINS + TEMPO_UNMEASURED_WHERE)
    suspend fun countTempoUnmeasured(): Int

    /**
     * The BACKFILL stale-measurement lane for the DSD decimator cascade.
     * The DSD-scoped sibling of [staleTruePeakCandidates]: DSD songs that HAVE a `loudness_measurements` row
     * measured before [cutoffMs] (the caller passes
     * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS]), whose
     * stored figures therefore came through the previous decimator. Same projection, same parked exclusion; the
     * worker re-measures each and overwrites the row in place.
     *
     * "DSD" is the union [isDsdByMimeOrCompression] states: the caller passes [SongEntity.DSD_MIME_TYPES] as
     * [dsdMimeTypes] (matched case-folded) and [SongEntity.DSD_COMPRESSION_TYPES] (WVDSD, DST, DSD) as
     * [dsdCompressionTypes] (matched with trailing spaces trimmed, the DSDIFF CMPR 4CC convention), so this
     * predicate cannot drift from the sets. A song measured before the true-peak cutoff is in
     * [staleTruePeakCandidates] too; the caller de-duplicates by id.
     *
     * A standing predicate like its siblings (derived, never latched).
     */
    @Query(
        "SELECT songs.id AS id, songs.durationMs AS durationMs, " +
            "songs.bitDepth AS bitDepth, songs.sampleRate AS sampleRate, " +
            "songs.albumId AS albumId, songs.artist AS artist, " +
            "songs.canonicalLocation AS canonicalLocation, " +
            "songs.mimeType AS mimeType, " +
            "songs.compressionType AS compressionType " +
            STALE_LANE_FROM_JOINS +
            STALE_DSD_DECIMATOR_WHERE +
            " AND songs.id > :afterId ORDER BY songs.id LIMIT :limit"
    )
    suspend fun staleDsdDecimatorCandidatesPage(
        cutoffMs: Long,
        dsdMimeTypes: Collection<String>,
        dsdCompressionTypes: Collection<String>,
        afterId: Long,
        limit: Int,
    ): List<BackfillCandidateRow>

    /** [staleDsdDecimatorCandidatesPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun staleDsdDecimatorCandidates(
        cutoffMs: Long,
        dsdMimeTypes: Collection<String>,
        dsdCompressionTypes: Collection<String>,
    ): List<BackfillCandidateRow> =
        drainKeyset(SONGS_PAGE_SIZE, { it.id }) { afterId, limit ->
            staleDsdDecimatorCandidatesPage(cutoffMs, dsdMimeTypes, dsdCompressionTypes, afterId, limit)
        }

    /** The COUNT twin of [staleDsdDecimatorCandidates], the same joins and predicate. */
    @Query("SELECT COUNT(*) " + STALE_LANE_FROM_JOINS + STALE_DSD_DECIMATOR_WHERE)
    suspend fun countStaleDsdDecimator(
        cutoffMs: Long,
        dsdMimeTypes: Collection<String>,
        dsdCompressionTypes: Collection<String>,
    ): Int

    /**
     * Full live-library anchor-scan set.
     *
     * Consumers include the loudness archive restore ([com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo])
     * and export ([com.voxmachinaaudio.player.data.loudness.backup.LoudnessMeasurementExporter]),
     * the anchor reconcilers ([com.voxmachinaaudio.player.data.loudness.LoudnessAnchorReconciler],
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentAnchorReconciler]) and the playlist
     * transfer (`PlaybackViewModel`'s transfer facade; `PlaylistTransfer.loadLibraryRows` takes this call). The archive
     * restore and the two reconcilers each derive a
     * [com.voxmachinaaudio.player.data.loudness.LoudnessAnchor.Stamp] for each
     * live song they match; the export derives no Stamp, only a listener-facing path; the playlist transfer
     * reads the path identity and display fields only. Grep the callers for the
     * current set:
     *  - **Restore**: a mass run of the anchor cascade
     *    ([com.voxmachinaaudio.player.data.loudness.LoudnessAnchor.resolve])
     *    against every live song, grouped by [title]/[artist]/[durationMs]
     *    (the [com.voxmachinaaudio.player.data.dedup.fingerprintOf] inputs
     *    — the fingerprint itself is NOT stored on `songs`, so the caller
     *    re-derives it here exactly as [com.voxmachinaaudio.player.data.dedup.computeFingerprint]
     *    does for a [SongEntity]).
     *  - **Export**: [canonicalLocation]/[fileName] supply the path-keyed CSV
     *    row identity.
     *  - **Playlist transfer** (read through
     *    `PlaybackViewModel.exportPlaylists` / `importPlaylists`): the playlist writer
     *    ([com.voxmachinaaudio.player.data.m3u.M3uScrollWriter]) reads each
     *    entry's song through this projection — [canonicalLocation]/[fileName]
     *    name the track, [title]/[artist]/[durationMs] fill its display line — and the
     *    playlist resolver ([com.voxmachinaaudio.player.data.m3u.M3uScrollResolver])
     *    builds its path maps from the same rows.
     *
     * Unordered — callers group/sort as their own concern (same house shape
     * as [backfillCandidates]).
     */
    @Query(
        "SELECT songs.id AS songId, songs.title AS title, songs.artist AS artist, " +
            "songs.durationMs AS durationMs, songs.bitDepth AS bitDepth, " +
            "songs.sampleRate AS sampleRate, songs.mimeType AS mimeType, " +
            "songs.fileSize AS fileSize, songs.canonicalLocation AS canonicalLocation, " +
            "songs.fileName AS fileName " +
            "FROM songs WHERE songs.id > :afterId ORDER BY songs.id LIMIT :limit"
    )
    suspend fun loudnessAnchorScanRowsPage(afterId: Long, limit: Int): List<LoudnessAnchorScanRow>

    /** [loudnessAnchorScanRowsPage] drained in bounded pages ([drainKeyset]); same result as one whole read. */
    suspend fun loudnessAnchorScanRows(): List<LoudnessAnchorScanRow> =
        drainKeyset(SONGS_PAGE_SIZE, { it.songId }) { afterId, limit -> loudnessAnchorScanRowsPage(afterId, limit) }
}

/**
 * Projection for [SongDao.loudnessAnchorScanRows]. Carries exactly the fields a live song
 * contributes to the anchor cascade ([title]/[artist]/[durationMs] — the fingerprint inputs
 * — plus [bitDepth]/[sampleRate]/[mimeType]/[fileSize], the four
 * format-discriminator columns) and the two path columns the export needs
 * ([canonicalLocation]/[fileName], which the playlist transfer reads as well) —
 * nothing else.
 */
data class LoudnessAnchorScanRow(
    val songId: Long,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val bitDepth: Int?,
    val sampleRate: Int?,
    val mimeType: String?,
    val fileSize: Long?,
    val canonicalLocation: String,
    val fileName: String,
)

/**
 * Narrow projection for [SongDao.backfillCandidates] — the BACKFILL work-list
 * candidate set (see [SongDao.backfillCandidates] KDoc for the DSD-inclusion rule).
 *
 * Carries the cheapest-first cost inputs ([durationMs], [bitDepth],
 * [sampleRate]) plus the played-neighborhood promotion join keys ([albumId],
 * [artist], [canonicalLocation]) plus [mimeType]/[compressionType] (the two
 * DSD-cohort discriminator keys — see [SongDao.backfillCandidates] KDoc) —
 * exactly what [BackfillOrderingCascade] and its caller need and nothing else
 * (no title, no uri; those are re-read from `songs` at decode time by the
 * worker, same shape as [QueueDomainScanner.measureOne]'s own
 * `songDao.findSongById` re-read).
 *
 * **[isWavPackDsd] and [isDsd] are the single derivation points for the two
 * DSD-cohort discriminators.**
 * [isWavPackDsd] covers the compressionType-keyed cohort alone
 * ([SongEntity.DSD_COMPRESSION_TYPES] requires a `trimEnd(' ')` before
 * membership, the DFF/DSDIFF CMPR 4CC convention leaving a trailing space on
 * `"DST "`/`"DSD "` — see that set's own KDoc; this property performs that
 * trim once here rather than at every caller, matching [SongEntity.toSong]'s
 * own [isDsdByMimeOrCompression] (compression half, `trimEnd(' ')`)
 * exactly). [isDsd] is the UNION predicate —
 * mime-keyed OR compressionType-keyed — the single membership test
 * [BackfillOrderingCascade]'s [BackfillOrderingCascade.Tier.DSD_LAST] tier
 * consumes; a caller needing "is this row DSD at all, regardless of which
 * signal" should read [isDsd], never re-derive the OR by hand.
 */
data class BackfillCandidateRow(
    val id: Long,
    val durationMs: Long,
    val bitDepth: Int?,
    val sampleRate: Int?,
    val albumId: Long,
    val artist: String,
    val canonicalLocation: String,
    val mimeType: String?,
    val compressionType: String?,
) {
    /** True if this row's [compressionType] marks it as DSD-content WavPack. */
    val isWavPackDsd: Boolean
        get() = isDsdByMimeOrCompression(null, compressionType)

    /**
     * True if this row is DSD by EITHER signal — [mimeType] in
     * [SongEntity.DSD_MIME_TYPES] (case-folded, matching [SongEntity.toSong]'s
     * own `mimeType?.lowercase()` idiom) OR [isWavPackDsd]. The single
     * union-membership test for "is this candidate DSD at all"
     * ([BackfillOrderingCascade]'s DSD-last ordering tier and
     * [com.voxmachinaaudio.player.data.loudness.scan.BackfillPass]'s
     * re-measure check consume this property rather than re-deriving the OR
     * at their own call sites).
     */
    val isDsd: Boolean
        get() = isDsdByMimeOrCompression(mimeType, compressionType)
}
