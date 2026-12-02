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
import kotlinx.coroutines.flow.Flow

/**
 * Bounded review-projection DAO.
 *
 * [DiscogsReviewRepository.observeQueueRows][com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRepository.observeQueueRows]
 * and [EnrichmentReviewRepository.observeQueueRows] source their
 * song/candidate legs here rather than from
 * [com.voxmachinaaudio.player.data.db.SongDao.allSongsForRediscovery]
 * (the WHOLE `songs` table — up to a 50k-row library's full 36-column
 * projection) and their own DAO's whole-table `observeAll()`, which would be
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
 * is still read via that table's own `observeAll()` (unbounded), and both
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
    @Query(
        "SELECT songs.* FROM songs " +
            "INNER JOIN pending_discogs_enrichment AS pde ON pde.songId = songs.id"
    )
    fun songsPendingDiscogsReview(): Flow<List<SongEntity>>

    /**
     * Songs currently tracked by the AcoustID/MusicBrainz enrichment
     * pipeline — the bounded sibling of
     * [com.voxmachinaaudio.player.data.db.SongDao.allSongsForRediscovery]
     * consumed by [EnrichmentReviewRepository.observeQueueRows].
     */
    @Query(
        "SELECT songs.* FROM songs " +
            "INNER JOIN pending_enrichment AS pe ON pe.songId = songs.id"
    )
    fun songsPendingEnrichmentReview(): Flow<List<SongEntity>>

    /**
     * Discogs candidate rows for songs currently tracked by the Discogs
     * review pipeline — the bounded sibling of
     * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateDao.observeAll]
     * consumed by
     * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRepository.observeQueueRows].
     * A candidate row surviving for a song whose `pending_discogs_enrichment`
     * row has since been removed (a stale set from a prior pass) is
     * correctly excluded, same as the OLD `candidatesBySong[pending.songId]`
     * lookup already ignored anything outside the pending set's own keys.
     */
    @Query(
        "SELECT discogs_candidate.* FROM discogs_candidate " +
            "INNER JOIN pending_discogs_enrichment AS pde ON pde.songId = discogs_candidate.songId"
    )
    fun discogsCandidatesPendingReview(): Flow<List<DiscogsCandidateEntity>>

    /**
     * Enrichment candidate rows for songs currently tracked by the
     * AcoustID/MusicBrainz enrichment pipeline — the bounded sibling of
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateDao.observeAll]
     * consumed by [EnrichmentReviewRepository.observeQueueRows]. Same
     * stale-candidate exclusion posture as [discogsCandidatesPendingReview].
     */
    @Query(
        "SELECT enrichment_candidate.* FROM enrichment_candidate " +
            "INNER JOIN pending_enrichment AS pe ON pe.songId = enrichment_candidate.songId"
    )
    fun enrichmentCandidatesPendingReview(): Flow<List<EnrichmentCandidateEntity>>
}
