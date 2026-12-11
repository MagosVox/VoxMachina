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

package com.voxmachinaaudio.player.data.enrichment.review

import androidx.room.Dao
import androidx.room.Query
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateEntity
import com.voxmachinaaudio.player.data.db.CANDIDATE_SONG_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.SONGS_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.drainKeyset
import com.voxmachinaaudio.player.data.db.tickerDrain
import kotlinx.coroutines.flow.Flow

/**
 * Bounded review-projection DAO.
 *
 * [DiscogsReviewRepository.observeQueueRows][com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRepository.observeQueueRows]
 * and [EnrichmentReviewRepository.observeQueueRows] source their
 * song/candidate legs here rather than from
 * [com.voxmachinaaudio.player.data.db.SongDao.allSongsForRediscovery]
 * (the WHOLE `songs` table — up to a 50k-row library's full 36-column
 * projection) and a read of their candidate table's every row, which would be
 * re-materialized on EVERY three-way `combine()` recombination even though
 * only the songs/candidates the relevant `pending_*` table's OWN row set
 * currently names are ever consulted (`songsById[pending.songId]`). That
 * pending cohort can only grow, so the whole-table read would be a
 * continuously-paid scale cost borne by the review surface alone.
 *
 * Every query here `INNER JOIN`s against the owning `pending_*` table so the
 * DATABASE does the scoping — a song/candidate not currently tracked by the
 * review queue is never pulled into memory at all, rather than fetched and
 * discarded in Kotlin.
 *
 * **A dedicated `@Dao` interface, deliberately NOT methods added to
 * [com.voxmachinaaudio.player.data.db.SongDao] /
 * [EnrichmentCandidateEntity]'s own DAO /
 * [DiscogsCandidateEntity]'s own DAO (same precedent as
 * [com.voxmachinaaudio.player.data.enrichment.FingerprintCandidateDao]
 * — see that class's own class KDoc for the full Interface Segregation
 * rationale).** `SongDao` alone has 30+ hand-fake test doubles
 * across this suite (`StubSongDao`, `FakeSongDao`, `NoopSongDao`, etc.);
 * adding an abstract member there is a genuinely new abstract member EVERY
 * one of them would need to implement, purely to satisfy the compiler for
 * tests that have nothing to do with the review queue. Room supports
 * multiple `@Dao` interfaces over the same tables with no schema cost — this
 * repository-review concern depends on this ONE small interface instead of
 * the full `SongDao`/`EnrichmentCandidateDao`/`DiscogsCandidateDao` surfaces.
 *
 * **Sargable, no new index needed.** Every join key on every query below is
 * already a primary key or an existing FK index (`songs.id`,
 * `pending_discogs_enrichment.songId`, `pending_enrichment.songId`,
 * `discogs_candidate.songId`, `enrichment_candidate.songId` — see each
 * entity's own class KDoc `indices`); no `SongDao.kt:2114-2132`-style
 * tripwire applies here.
 *
 * **Reactive on BOTH joined tables, by design.** Room's `@Query` invalidation
 * tracks every table an SQL statement references — a write to either side of
 * a join re-fires that Flow, exactly the reactivity each review repository's
 * three-way `combine()` needs (a song's own tag edit must still refresh the
 * review row; a stage/attempt write must still refresh which songs are
 * tracked at all).
 *
 * **What this does NOT bound.** The owning `pending_*` table's OWN row set
 * is still read whole via that table's own `observeAll()` (in bounded pages, but every row), and both
 * ViewModels' `queueRows`/`sortedQueueRows`, their tier-chip counts, and the
 * FastScrollSidebar A-Z index in both review Screens treat that emitted list
 * as the complete, authoritative queue. A UI-viewport page/offset window on
 * the pending table itself would silently break those (wrong tier totals, an
 * incomplete A-Z index, a bulk-accept sweep that only reaches the current
 * page). This DAO bounds only the songs/candidates joined against that
 * cohort.
 */
@Dao
interface ReviewProjectionDao {

    /**
     * Songs currently tracked by the Discogs review pipeline — the bounded
     * sibling of
     * [com.voxmachinaaudio.player.data.db.SongDao.allSongsForRediscovery]
     * consumed by
     * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRepository.observeQueueRows].
     */
    fun songsPendingDiscogsReview(): Flow<List<SongEntity>> =
        tickerDrain(songsPendingDiscogsReviewTicker()) {
            drainKeyset(SONGS_PAGE_SIZE, { it.id }, ::songsPendingDiscogsReviewPage)
        }

    /** One bounded page of [songsPendingDiscogsReview]: the joined songs after [afterId] in `id` order
     *  (36 columns, about 3.8 KB a row at the stated average widths, 200 rows is 0.76 MB). */
    @Query(
        "SELECT songs.* FROM songs " +
            "INNER JOIN pending_discogs_enrichment AS pde ON pde.songId = songs.id " +
            "WHERE songs.id > :afterId ORDER BY songs.id LIMIT :limit"
    )
    suspend fun songsPendingDiscogsReviewPage(afterId: Long, limit: Int): List<SongEntity>

    /** Change ticker for [songsPendingDiscogsReview]: the same join, so a committed change to either
     *  table is one emission, a cue to re-read, not a value. Never add `distinctUntilChanged`. */
    @Query(
        "SELECT COUNT(*) FROM songs " +
            "INNER JOIN pending_discogs_enrichment AS pde ON pde.songId = songs.id"
    )
    fun songsPendingDiscogsReviewTicker(): Flow<Long>

    /**
     * Songs currently tracked by the AcoustID/MusicBrainz enrichment
     * pipeline — the bounded sibling of
     * [com.voxmachinaaudio.player.data.db.SongDao.allSongsForRediscovery]
     * consumed by [EnrichmentReviewRepository.observeQueueRows].
     */
    fun songsPendingEnrichmentReview(): Flow<List<SongEntity>> =
        tickerDrain(songsPendingEnrichmentReviewTicker()) {
            drainKeyset(SONGS_PAGE_SIZE, { it.id }, ::songsPendingEnrichmentReviewPage)
        }

    /** One bounded page of [songsPendingEnrichmentReview]: the joined songs after [afterId] in `id` order
     *  (about 3.8 KB a row, 200 rows is 0.76 MB). */
    @Query(
        "SELECT songs.* FROM songs " +
            "INNER JOIN pending_enrichment AS pe ON pe.songId = songs.id " +
            "WHERE songs.id > :afterId ORDER BY songs.id LIMIT :limit"
    )
    suspend fun songsPendingEnrichmentReviewPage(afterId: Long, limit: Int): List<SongEntity>

    /** Change ticker for [songsPendingEnrichmentReview]: the same join, one emission per committed
     *  change to either table. Never add `distinctUntilChanged`. */
    @Query(
        "SELECT COUNT(*) FROM songs " +
            "INNER JOIN pending_enrichment AS pe ON pe.songId = songs.id"
    )
    fun songsPendingEnrichmentReviewTicker(): Flow<Long>

    /**
     * Discogs candidate rows for songs currently tracked by the Discogs
     * review pipeline — bounded to the candidate rows of the songs the pending table names,
     * not the whole candidate table,
     * consumed by
     * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRepository.observeQueueRows].
     * A candidate row surviving for a song whose `pending_discogs_enrichment`
     * row has since been removed (a stale set from a prior pass) is
     * correctly excluded, same as the OLD `candidatesBySong[pending.songId]`
     * lookup already ignored anything outside the pending set's own keys.
     */
    fun discogsCandidatesPendingReview(): Flow<List<DiscogsCandidateEntity>> =
        tickerDrain(discogsCandidatesPendingReviewTicker()) {
            drainKeyset(CANDIDATE_SONG_PAGE_SIZE, { it.songId }, ::discogsCandidatesPendingReviewPage)
        }

    /**
     * One bounded page of [discogsCandidatesPendingReview]: every candidate row of the next [limit]
     * pending songs that have candidates, after [afterId], in `(songId, rank)` order. The composite
     * key `(songId, rank)` is never split across pages: a page ends on a song boundary, so the keyset
     * is `songId`. A page has at least one row per song, so a page shorter than [limit] rows is the
     * last ([drainKeyset]'s stop rule); at most 5 rows a song, 100 songs about 0.55 MB
     * ([CANDIDATE_SONG_PAGE_SIZE]).
     */
    @Query(
        "SELECT discogs_candidate.* FROM discogs_candidate " +
            "WHERE discogs_candidate.songId IN (" +
            "SELECT DISTINCT c.songId FROM discogs_candidate AS c " +
            "INNER JOIN pending_discogs_enrichment AS pde ON pde.songId = c.songId " +
            "WHERE c.songId > :afterId ORDER BY c.songId LIMIT :limit) " +
            "ORDER BY discogs_candidate.songId, discogs_candidate.rank"
    )
    suspend fun discogsCandidatesPendingReviewPage(afterId: Long, limit: Int): List<DiscogsCandidateEntity>

    /** Change ticker for [discogsCandidatesPendingReview]: the same join, one emission per committed
     *  change to either table. Never add `distinctUntilChanged`. */
    @Query(
        "SELECT COUNT(*) FROM discogs_candidate " +
            "INNER JOIN pending_discogs_enrichment AS pde ON pde.songId = discogs_candidate.songId"
    )
    fun discogsCandidatesPendingReviewTicker(): Flow<Long>

    /**
     * Enrichment candidate rows for songs currently tracked by the
     * AcoustID/MusicBrainz enrichment pipeline — bounded to the candidate rows of the songs the
     * pending table names, not the whole candidate table,
     * consumed by [EnrichmentReviewRepository.observeQueueRows]. Same
     * stale-candidate exclusion posture as [discogsCandidatesPendingReview].
     */
    fun enrichmentCandidatesPendingReview(): Flow<List<EnrichmentCandidateEntity>> =
        tickerDrain(enrichmentCandidatesPendingReviewTicker()) {
            drainKeyset(CANDIDATE_SONG_PAGE_SIZE, { it.songId }, ::enrichmentCandidatesPendingReviewPage)
        }

    /** One bounded page of [enrichmentCandidatesPendingReview], the same song-boundary shape as
     *  [discogsCandidatesPendingReviewPage]; at most 6 rows a song, 100 songs about 0.36 MB. */
    @Query(
        "SELECT enrichment_candidate.* FROM enrichment_candidate " +
            "WHERE enrichment_candidate.songId IN (" +
            "SELECT DISTINCT c.songId FROM enrichment_candidate AS c " +
            "INNER JOIN pending_enrichment AS pe ON pe.songId = c.songId " +
            "WHERE c.songId > :afterId ORDER BY c.songId LIMIT :limit) " +
            "ORDER BY enrichment_candidate.songId, enrichment_candidate.rank"
    )
    suspend fun enrichmentCandidatesPendingReviewPage(afterId: Long, limit: Int): List<EnrichmentCandidateEntity>

    /** Change ticker for [enrichmentCandidatesPendingReview]: the same join, one emission per committed
     *  change to either table. Never add `distinctUntilChanged`. */
    @Query(
        "SELECT COUNT(*) FROM enrichment_candidate " +
            "INNER JOIN pending_enrichment AS pe ON pe.songId = enrichment_candidate.songId"
    )
    fun enrichmentCandidatesPendingReviewTicker(): Flow<Long>
}
