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

package com.voxmachinaaudio.player.data.rediscovery.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

/**
 * Lightweight projection for bulk fatigue pre-fetch queries.
 *
 * Used by [RediscoveryDao.getAppearancesSince] to fetch all appearance rows in the
 * fatigue window without materializing full [ShelfAppearanceEntity] instances. Callers
 * build a `Map<Pair<String,Long>, List<String>>` keyed by (slug, songId) and pass it
 * as a pure in-memory fatigueProvider lambda — eliminating per-song [runBlocking] calls.
 */
public data class ShelfAppearanceProjection(
    val slug: String,
    val songId: Long,
    val dayKey: String,
)

/**
 * DAO for the three Rediscovery Augury persistence tables: `shelf_materializations`,
 * `shelf_appearances`, and `shelf_materialization_trace`.
 */
@Dao
public interface RediscoveryDao {


    /**
     * Upsert a shelf materialization row.
     * REPLACE conflict strategy: re-materialization on the same (slug, dayKey, chunk)
     * overwrites the prior snapshot.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public suspend fun upsertMaterialization(entity: ShelfMaterializationEntity)

    /**
     * Retrieve the current materialization for a slug on a given dayKey and chunk.
     *
     * [chunk] is NOT NULL with empty-string sentinel for
     * DAILY-refresh rows. Callers MUST pass `""` for DAILY shelves and the chunk name
     * (e.g. `Chunk.DAWN.name`) for CHUNK_TRANSITION shelves. See
     * ShelfMaterializationEntity KDoc for the sentinel design rationale.
     */
    @Query(
        "SELECT * FROM shelf_materializations " +
            "WHERE slug = :slug AND dayKey = :dayKey AND chunk = :chunk " +
            "LIMIT 1"
    )
    public suspend fun getMaterialization(
        slug: String,
        dayKey: String,
        chunk: String,
    ): ShelfMaterializationEntity?

    /**
     * Retrieve all non-hidden materializations for a dayKey (UI read path).
     * Returns rows in ascending slug order; caller reorders by shelf priority.
     */
    @Query(
        "SELECT * FROM shelf_materializations " +
            "WHERE dayKey = :dayKey AND hidden = 0"
    )
    public suspend fun getVisibleMaterializations(dayKey: String): List<ShelfMaterializationEntity>


    /**
     * Insert one appearance record.
     *
     * `@Insert(onConflict = IGNORE)` is a defensive no-op against the autoincrement PK;
     * the schema declares no composite UNIQUE, so IGNORE-on-conflict cannot fire for semantic
     * duplicates. Per-day idempotency lives at [replaceAppearancesForSlugDay], which deletes the
     * (slug, dayKey) shard inside a `@Transaction` before re-inserting.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    public suspend fun insertAppearance(entity: ShelfAppearanceEntity)

    /**
     * Batch insert appearances — internal delegate called by [replaceAppearancesForSlugDay].
     *
     * `@Insert(onConflict = IGNORE)` is a defensive no-op against the autoincrement PK;
     * the schema declares no composite UNIQUE, so IGNORE-on-conflict cannot fire for semantic
     * duplicates. Per-day idempotency lives at [replaceAppearancesForSlugDay], which deletes the
     * (slug, dayKey) shard inside a `@Transaction` before re-inserting.
     *
     * **Retention note:** this method is the internal delegate consumed by
     * [replaceAppearancesForSlugDay]'s `@Transaction` body. Orchestrators call
     * [replaceAppearancesForSlugDay], not this method directly.
     */
    @Transaction
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    public suspend fun insertAppearances(entities: List<ShelfAppearanceEntity>)

    /**
     * Delete all [ShelfAppearanceEntity] rows for the given (slug, dayKey) shard.
     *
     * Called inside [replaceAppearancesForSlugDay]'s `@Transaction` body before the
     * re-insert. Deletes the full shard atomically so the subsequent insert yields
     * exactly the new row set — not the old rows plus the new ones.
     */
    @Query("DELETE FROM shelf_appearances WHERE slug = :slug AND dayKey = :dayKey")
    public suspend fun deleteAppearancesForSlugDay(slug: String, dayKey: String)

    /**
     * Idempotent shard-replace: delete the (slug, dayKey) shard, then batch-insert [rows],
     * all within a single `@Transaction` so Room serializes the operation correctly.
     *
     * This is the canonical write path for orchestrators (both [RediscoveryDailyPrecompute]
     * and [RediscoveryChunkMaterialize]). WorkManager retry, cold-launch double-trigger, and
     * any future re-materialization path all converge here and produce a clean shard with
     * exactly the new row set — regardless of what was there before.
     *
     * [insertAppearances] is retained as the internal delegate.
     */
    @Transaction
    public suspend fun replaceAppearancesForSlugDay(
        slug: String,
        dayKey: String,
        rows: List<ShelfAppearanceEntity>,
    ) {
        deleteAppearancesForSlugDay(slug, dayKey)
        insertAppearances(rows)
    }

    /**
     * One-shot prune: delete every [ShelfAppearanceEntity] row that
     * is NOT the `MIN(id)` survivor for its `(slug, songId, dayKey)` group.
     *
     * Cleans duplicate appearance rows left by earlier builds that inflated the fatigue
     * ledger. Returns the
     * number of deleted rows (Room maps `@Query DELETE` returning `Int` to the
     * affected-row count), logged by the one-shot caller for visibility.
     *
     * Called at most once per device install, gated by
     * [com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryPreferenceStore.witnessedWirePruneCompleted].
     * Subsequent cold launches hit the flag and return 0 without touching the DB.
     */
    @Query(
        "DELETE FROM shelf_appearances WHERE id NOT IN (" +
            "SELECT MIN(id) FROM shelf_appearances GROUP BY slug, songId, dayKey)"
    )
    public suspend fun pruneDuplicateAppearances(): Int

    /**
     * Fetch recent dayKeys for fatigue decay lookup.
     *
     * Returns the dayKey values where (slug, songId) appeared within the last
     * [withinDays] days relative to [today]. The fatigueDecay function needs only
     * the list of dayKeys, not the full rows.
     */
    @Query(
        "SELECT dayKey FROM shelf_appearances " +
            "WHERE slug = :slug AND songId = :songId " +
            "AND dayKey >= :cutoffDayKey"
    )
    public suspend fun getRecentAppearanceDayKeys(
        slug: String,
        songId: Long,
        cutoffDayKey: String,
    ): List<String>

    /**
     * Prune appearances older than [cutoffDayKey] for active slugs.
     * Called at daily precompute.
     */
    @Query(
        "DELETE FROM shelf_appearances " +
            "WHERE dayKey < :cutoffDayKey"
    )
    public suspend fun pruneAppearancesBefore(cutoffDayKey: String)

    /**
     * Remove all appearances for slugs no longer in active_slugs.
     * Called with the list of current active slugs.
     */
    @Query(
        "DELETE FROM shelf_appearances " +
            "WHERE slug NOT IN (:activeSlugs)"
    )
    public suspend fun pruneAppearancesForRemovedSlugs(activeSlugs: List<String>)


    /**
     * Retrieve the earliest [ShelfMaterializationEntity.firstRenderDayKey] for a slug
     * where [ShelfMaterializationEntity.hidden] = 0.
     *
     * Used by [RediscoveryDailyPrecompute] to carry forward the first non-hidden dayKey
     * across re-materializations. Returns null if the slug has never materialized non-hidden.
     */
    @Query(
        "SELECT firstRenderDayKey FROM shelf_materializations " +
            "WHERE slug = :slug AND hidden = 0 AND firstRenderDayKey IS NOT NULL " +
            "ORDER BY dayKey ASC LIMIT 1"
    )
    public suspend fun getFirstNonHiddenDayKey(slug: String): String?

    /**
     * Retrieve all materializations for a given dayKey.
     *
     * **Currently unwired in production.**
     * [com.voxmachinaaudio.player.data.rediscovery.schedule.RediscoveryMaterializationReader.readAllMaterializations]
     * is built atop per-slug [getMaterialization] calls; this bulk variant has no production caller.
     * Either wire this for the per-day bulk path (small
     * efficiency win — one query instead of eight per render), or remove
     * the declaration as dead code. Kept declared for now because the Room-generated
     * accessor is zero-cost when unused.
     */
    @Query(
        "SELECT * FROM shelf_materializations " +
            "WHERE dayKey = :dayKey"
    )
    public suspend fun getAllMaterializationsForDay(dayKey: String): List<ShelfMaterializationEntity>

    /**
     * Bulk pre-fetch of all appearance rows at or after [sinceDayKey] for all slugs.
     *
     * Called ONCE before the shelf scoring loop to build an in-memory fatigue map,
     * eliminating per-song [runBlocking] DAO calls inside the fatigueProvider lambda.
     *
     * Callers build `Map<Pair<String,Long>, List<String>>` keyed by (slug, songId) and
     * wire: `{ slug, songId, _ -> appearances[slug to songId] ?: emptyList() }`.
     *
     * [sinceDayKey]: inclusive lower bound — production callers pass
     * `today.minusDays(FATIGUE_LOOKUP_DAYS).toString()` where FATIGUE_LOOKUP_DAYS = 7L
     * to match the shelf-appearances prune horizon. The 7-day fetch is intentionally
     * wider than the 3-day decay window; [rediscoveryFatigueDecay] self-windows
     * to `{yesterday, twoDaysAgo, threeDaysAgo}` so the extra days contribute 0.
     */
    @Query(
        "SELECT slug, songId, dayKey FROM shelf_appearances " +
            "WHERE dayKey >= :sinceDayKey ORDER BY slug, songId"
    )
    public suspend fun getAppearancesSince(sinceDayKey: String): List<ShelfAppearanceProjection>
}
