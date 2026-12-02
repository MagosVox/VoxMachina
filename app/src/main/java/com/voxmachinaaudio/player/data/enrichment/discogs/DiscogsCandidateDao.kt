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

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/**
 * DAO over `discogs_candidate`.
 *
 * **Mirrors [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateDao]'s
 * own shape**, including its `replaceAllForSong`
 * transactional delete+insert idiom (that DAO's own KDoc explains the
 * crash-window this closes).
 */
@Dao
interface DiscogsCandidateDao {

    /** Insert (or REPLACE, keyed on the composite `(songId, rank)` PK) every
     *  row in [rows] — [DiscogsFetchPass]'s own SEARCH-stage writer. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<DiscogsCandidateEntity>)

    /** Every candidate row for [songId], ordered by
     *  [DiscogsCandidateEntity.rank] (Discogs' own response order — never
     *  re-sorted by [DiscogsCandidateEntity.relevance]). */
    @Query("SELECT * FROM discogs_candidate WHERE songId = :songId ORDER BY rank ASC")
    suspend fun findBySongId(songId: Long): List<DiscogsCandidateEntity>

    /**
     * The single highest-[DiscogsCandidateEntity.relevance] candidate for
     * [songId] — [DiscogsFetchPass]'s own RESOLVE-stage target selection
     * (the derived confidence decides which candidate the
     * bounded `/releases/{id}` resource fetch spends its rate-limit budget
     * on, never Discogs' own `rank` alone). Ties broken by `rank ASC` (the
     * lower/earlier Discogs search hit wins a tie — deterministic, never
     * arbitrary SQLite row order).
     */
    @Query("SELECT * FROM discogs_candidate WHERE songId = :songId ORDER BY relevance DESC, rank ASC LIMIT 1")
    suspend fun findTopCandidate(songId: Long): DiscogsCandidateEntity?

    /**
     * [DiscogsFetchStage.RESOLVE]'s own writer — folds a resolved
     * `/releases/{id}` fetch's fields into the SINGLE `(songId, rank)`
     * candidate row [DiscogsFetchPass] resolved (mirrors
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateDao.updateArtLocator]'s
     * own single-row late-stage update shape). No-op if no row exists at
     * that `(songId, rank)`.
     *
     * **This SAME RESOLVE-stage write also persists** [DiscogsTrackMatcher]'s own
     * matched-track detail (six `matchedTrack*` columns,
     * [DiscogsCandidateEntity]'s own class KDoc) — the identical `/releases/
     * {id}` fetch already produced [genres]/[styles]/[labels]/[catalogNumber]
     * carries `tracklist[]` too, so this is one write, not two.
     *
     * **It also carries the release metadata** — the
     * IDENTICAL `/releases/{id}` fetch also carries `released`/`identifiers`/
     * `formats`/`extraartists`, so [releaseDate]/[barcode]/[media]/
     * [composer]/[producer]/[engineer]/[mixer] land in this same UPDATE, not
     * a second write. All default `null` so a caller that omits them stays
     * source-compatible.
     *
     * **[relevance]/[isExactMatch]** fold in
     * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsMatchEngine.applyResolveBoost]'s
     * own RESOLVE-stage soft boosts (format + confirmed track-title), on top
     * of whatever [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsMatchEngine.scoreCandidates]
     * already derived at SEARCH time. Both default to the natural floor
     * (`0.0`/`false`) only for source-compatibility —
     * every production call site always passes a real, already-boosted pair.
     */
    @Query(
        "UPDATE discogs_candidate SET catalogNumber = :catalogNumber, genres = :genres, " +
            "styles = :styles, labels = :labels, resolved = 1, " +
            "relevance = :relevance, isExactMatch = :isExactMatch, " +
            "matchedTrackTitle = :matchedTrackTitle, matchedTrackArtist = :matchedTrackArtist, " +
            "matchedTrackNumber = :matchedTrackNumber, matchedTrackDiscNumber = :matchedTrackDiscNumber, " +
            "matchedTrackConfidence = :matchedTrackConfidence, matchedTrackIsConfident = :matchedTrackIsConfident, " +
            "releaseDate = :releaseDate, barcode = :barcode, media = :media, " +
            "composer = :composer, producer = :producer, engineer = :engineer, mixer = :mixer " +
            "WHERE songId = :songId AND rank = :rank"
    )
    suspend fun updateResolvedFields(
        songId: Long,
        rank: Int,
        catalogNumber: String?,
        genres: String,
        styles: String,
        labels: String,
        relevance: Double = 0.0,
        isExactMatch: Boolean = false,
        matchedTrackTitle: String? = null,
        matchedTrackArtist: String? = null,
        matchedTrackNumber: Int? = null,
        matchedTrackDiscNumber: Int? = null,
        matchedTrackConfidence: Double? = null,
        matchedTrackIsConfident: Boolean = false,
        releaseDate: String? = null,
        barcode: String? = null,
        media: String? = null,
        composer: String? = null,
        producer: String? = null,
        engineer: String? = null,
        mixer: String? = null,
    )

    /** Delete every candidate row for [songId] — the explicit-call mirror of
     *  the FK `onDelete = CASCADE`, mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateDao.deleteBySongId]. */
    @Query("DELETE FROM discogs_candidate WHERE songId = :songId")
    suspend fun deleteBySongId(songId: Long)

    /**
     * **The whole-table wipe half of the Discogs leg's own pipeline reset.**
     * Mirrors
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateDao.deleteAll]
     * — a bulk no-`WHERE` `DELETE`, always paired in the SAME
     * `db.withTransaction` block as
     * [PendingDiscogsEnrichmentDao.deleteAllForRestart]'s bulk
     * re-admit. Never touches `enrichment_records` (a different table
     * entirely — see that DAO's own sibling KDoc for the disjointness
     * argument).
     */
    @Query("DELETE FROM discogs_candidate")
    suspend fun deleteAll()

    /**
     * Atomically clears [songId]'s existing candidate set and writes [rows]
     * in its place, within ONE Room `@Transaction` — mirrors
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateDao.replaceAllForSong]
     * verbatim (that method's own KDoc explains the crash-window this
     * closes: a re-SEARCH returning fewer candidates than a prior write
     * cannot leave orphaned higher-rank rows behind).
     */
    @Transaction
    suspend fun replaceAllForSong(songId: Long, rows: List<DiscogsCandidateEntity>) {
        deleteBySongId(songId)
        insertAll(rows)
    }

    /** Live query over every `discogs_candidate` row — a future review-UI
     *  gate's own candidate-side Flow, mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateDao.observeAll].
     *  No current caller. */
    @Query("SELECT * FROM discogs_candidate")
    fun observeAll(): Flow<List<DiscogsCandidateEntity>>
}
