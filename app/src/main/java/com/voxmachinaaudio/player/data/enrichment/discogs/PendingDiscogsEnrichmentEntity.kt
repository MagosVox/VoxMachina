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

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entity for `pending_discogs_enrichment` — the Discogs work-queue row
 * tracking one song's progress through the Discogs enrichment pipeline.
 *
 * **Mirrors [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity]'s
 * own shape** — one row per song
 * admitted to the Discogs pipeline (PK = `songId`), disposable queue
 * bookkeeping re-derivable by re-admitting the song. **Deliberately a
 * SEPARATE table, never a shared row with [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity]**
 * — no source discriminator exists on the AcoustID shape to reuse, and
 * parallel review-queue tables per source are the deliberate design (only
 * the APPLIED-overlay/backup —
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity] — is
 * shared across sources).
 */
@Entity(
    tableName = "pending_discogs_enrichment",
    indices = [
        // Mirrors PendingEnrichmentEntity's own stage index — the fetch
        // pass's own per-stage work-list query (findByStage) filters on this
        // column; an unindexed scan degrades as the pending queue grows.
        Index(value = ["stage"]),
    ],
)
data class PendingDiscogsEnrichmentEntity(
    /** The `songs.id` this work-queue row tracks. Volatile: unlike its AcoustID
     *  sibling's row, this row is not carried on a re-key. It stays at the old
     *  id as disposable bookkeeping, and the song at its new id is admitted
     *  afresh by the admission query (stamped with its current
     *  [admittedAtGeneration]). */
    @PrimaryKey val songId: Long,
    /** Where this song currently sits in the Discogs pipeline — see
     *  [DiscogsFetchStage]. */
    val stage: DiscogsFetchStage,
    /** Recorded attempt count at the CURRENT [stage] since it last advanced
     *  or last reset — the bounded-retry-ceiling input (mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity.attemptCount]).
     *  Starts at 0 on row creation. */
    val attemptCount: Int = 0,
    /** Wall-clock instant of the most recent attempt (epoch ms), or null if
     *  no attempt has yet been made at the current [stage]. */
    val lastAttemptAtMs: Long? = null,
    /** Free-text reason the row landed at [DiscogsFetchStage.FAILED] — a
     *  genuinely-no-match search, or a deterministic-permanent
     *  malformed/not-found/song-missing request ONLY (an operational failure
     *  never reaches [FAILED], so this field is never a transient/ceiling
     *  reason). No production reader branches on this field's content. */
    val failureReason: String? = null,
    /** Wall-clock instant this row was first created (epoch ms) — the
     *  admission timestamp, for queue-age diagnostics. */
    val createdAtMs: Long,
    /** Wall-clock instant this row was last written (epoch ms) — refreshed
     *  on every stage transition / attempt record. */
    val updatedAtMs: Long,
    /**
     * **Staleness snapshot** — the [com.voxmachinaaudio.player.data.db.SongEntity.enrichmentWriteBackGeneration]
     * value observed at the moment this row was last (re-)admitted to
     * [DiscogsFetchStage.SEARCH].
     *
     * [DiscogsFetchPass]'s own stale-terminal-row sweep compares this
     * snapshot against the SONG'S CURRENT (live)
     * [com.voxmachinaaudio.player.data.db.SongEntity.enrichmentWriteBackGeneration] —
     * a mismatch means an enrichment-apply tag write landed on this song
     * SINCE this row last resolved, so a terminal ([DiscogsFetchStage.DONE]/
     * [DiscogsFetchStage.FAILED]) row is re-admitted to [DiscogsFetchStage.SEARCH]
     * ("a candidate whose keying tags changed is re-admitted to
     * the worker, never shown against a fresh baseline it wasn't matched
     * on"). Defaults `0L` to match [com.voxmachinaaudio.player.data.db.SongEntity.enrichmentWriteBackGeneration]'s
     * own default — a song never touched by
     * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator]
     * carries generation `0` on both sides, so no false-positive staleness
     * fires for it.
     */
    val admittedAtGeneration: Long = 0L,
    /**
     * **Lifetime re-admission counter.** Starts at `0` on row creation. No
     * production writer increments this column — it reads `0` for every row
     * indefinitely. **Never touched by [PendingDiscogsEnrichmentDao.recordReAdmission]**
     * (the unrelated tag-staleness re-admission — a DIFFERENT
     * mechanism, deliberately disjoint by design, see that method's own
     * KDoc) — this is a LIFETIME count across the whole row's history, not a
     * per-stage budget like [attemptCount]. The idempotent stage-skip branch
     * in [DiscogsFetchPass.processSearchStage] that keys on
     * `readmitCount > 0` is therefore presently unreachable, kept
     * defensively should a future re-admission mechanism populate this
     * column again.
     *
     * **Added in `MIGRATION_33_34`.**
     */
    val readmitCount: Int = 0,
)
