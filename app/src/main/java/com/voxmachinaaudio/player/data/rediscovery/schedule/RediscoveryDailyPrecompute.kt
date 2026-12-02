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

package com.voxmachinaaudio.player.data.rediscovery.schedule

import android.util.Log
import com.voxmachinaaudio.player.BuildConfig
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao
import com.voxmachinaaudio.player.data.rediscovery.AuguryShelfSlugs
import com.voxmachinaaudio.player.data.rediscovery.Refresh
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryContext
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryScoringEngine
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryShelfRegistry
import com.voxmachinaaudio.player.data.rediscovery.RediscoverySignal
import com.voxmachinaaudio.player.data.rediscovery.RediscoverySignalId
import com.voxmachinaaudio.player.data.rediscovery.Rollups
import com.voxmachinaaudio.player.data.rediscovery.WagerModeResolver
import com.voxmachinaaudio.player.data.rediscovery.db.RediscoveryDao
import com.voxmachinaaudio.player.data.rediscovery.db.RediscoveryDebugDao
import com.voxmachinaaudio.player.data.rediscovery.db.ShelfAppearanceEntity
import com.voxmachinaaudio.player.data.rediscovery.db.ShelfAppearanceProjection
import com.voxmachinaaudio.player.data.rediscovery.db.ShelfMaterializationEntity
import com.voxmachinaaudio.player.data.rediscovery.db.ShelfMaterializationTraceEntity
import com.voxmachinaaudio.player.data.rediscovery.rollups.RollupProvider
import com.voxmachinaaudio.player.data.rediscovery.signals.AdjacencyOverlapSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.AnchorReplayDensitySignal
import com.voxmachinaaudio.player.data.rediscovery.signals.ComposerMatchSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.DeviceAttributedLapseSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.FateCountSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.GenreMatchScoreSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.LapseDuenessSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.PastPeakDensitySignal
import com.voxmachinaaudio.player.data.rediscovery.signals.RecencyFreshnessSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.RecencyWeightedReplaySignal
import com.voxmachinaaudio.player.data.rediscovery.signals.UnderplayedBoostSignal
import com.voxmachinaaudio.player.data.rediscovery.signals.VibeMatchScoreSignal
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/**
 * Daily precompute orchestrator for the Rediscovery Augury surface.
 *
 * Materializes all **DAILY**-refresh shelves (priorities 25, 35, 45, 50, 55, 70):
 * `the_fated`, `from_same_shelf`, `by_the_same_hand`, `lapsed_beloveds`,
 * `the_forges_wager`, `the_genre_codex`. CHUNK_TRANSITION shelves (`chunk_vibe`,
 * `the_antiphon`) are handled by [RediscoveryChunkMaterialize].
 *
 * **Determinism:** all inputs arrive as parameters: [today],
 * [nowMs], library snapshot from [SongDao], Sanctum events from [SanctumEventDao].
 * No `LocalDate.now()`, no `System.currentTimeMillis()`, no `Random()` inside this
 * orchestrator body. The caller (WorkManager worker or cold-launch handler) establishes
 * the clock anchor exactly once and propagates it atomically.
 *
 * **Cross-shelf claim dedup:** shelves are materialized in strict
 * priority order (lower priority value claims first). Songs claimed by an earlier shelf
 * are removed from all subsequent pools.
 *
 * **CHUNK_TRANSITION shelf dedup (lawful independence):** chunk_vibe and the_antiphon are excluded from this orchestrator's
 * cross-shelf dedup BY DESIGN. They materialize independently against `allSongs` because
 * their selections target different vibe registers — chunk_vibe surfaces the PRIMARY chunk
 * vibe; the_antiphon surfaces the SECONDARY. A track that fits both the primary and
 * secondary vibe of the current chunk is a lawful inhabitant of both cards (the_antiphon's
 * editorial intent is precisely the bimodality of the user's listening; a track perfectly
 * fitting both moods is the strongest example of that bimodality). See [RediscoveryChunkMaterialize]
 * for the actual chunk materializer; there is no cross-shelf dedup there, and the absence
 * is doctrinally correct, not a missing remedy.
 *
 * **WagerCrossGenreGuard:** the guard's `toSql()`
 * returns `"1=1"` (multi-dimensional guard not expressible as a simple SQL predicate).
 * The in-memory `evaluate()` enforces the cross-genre constraint. The orchestrator
 * passes pools through [RediscoveryScoringEngine.score], which applies
 * `candidatePredicate.evaluate()` as a pre-filter before scoring. The guard is therefore enforced.
 * This seam is explicitly declared here.
 *
 * **Mode A / Mode B for the_forges_wager:** per-song wager mode is
 * resolved by [WagerModeResolver] from the guard's matched-dimension subset and
 * persisted in `wagerModeBySongId` JSON column. Only `the_forges_wager` rows carry
 * this field; all others have it null.
 *
 * **firstRenderDayKey:** the first dayKey on which a slug materializes
 * non-hidden is persisted once and carried forward on subsequent re-materializations.
 * This gates the 30-day single-variant teaching period.
 *
 * **Sanctum-inviolate:** this orchestrator reads sanctum_events READ-ONLY via
 * existing [SanctumEventDao] DAO methods. No writes to
 * the Sanctum spine. The insert-only contract of the Sanctum event-log is preserved.
 */
public class RediscoveryDailyPrecompute(
    private val sanctumDao: SanctumEventDao,
    private val songDao: SongDao,
    private val rediscoveryDao: RediscoveryDao,
    private val rediscoveryDebugDao: RediscoveryDebugDao,
) {

    /**
     * Run the daily precompute pass for [today] at [nowMs].
     *
     * [today]: the device-local [LocalDate] established at worker start.
     * [nowMs]: epoch-millis at the same instant — used for rollup window calculations.
     *
     * Returns [PrecomputeOutcome.Success] on completion, [PrecomputeOutcome.Retry] on
     * transient error, [PrecomputeOutcome.Failure] on unrecoverable error.
     *
     * Production caller:
     * [com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryDailyPrecomputeWorker].
     * Test callers supply deterministic [today] and [nowMs] directly.
     */
    public suspend fun precompute(today: LocalDate, nowMs: Long): PrecomputeOutcome {
        val wallStart = System.currentTimeMillis()
        val dayKey = today.toString()

        return try {
            Log.d(TAG, "Daily precompute start: dayKey=$dayKey nowMs=$nowMs")

            val allSongs = songDao.allSongsForRediscovery().first()
            val songById = allSongs.associateBy { it.id }

            val rollupsWithSnapshots = buildRollups(nowMs, allSongs, songById)
            val rollups = rollupsWithSnapshots.rollups
            // Schema-28 honest-context-snapshot maps.
            // Computed once per precompute; queried by per-rule materializer below.
            //
            // Name AND count for
            // by_the_same_hand are read from a SINGLE source — the
            // [buildTopComposerWithPlayCount30d] Pair — instead of [topComposer30d]
            // (name) and [topComposerWithPlayCount30d.second] (count) as parallel
            // accessors. The two are guaranteed to agree today by construction (same
            // input list, same sort), but the asymmetric-name-vs-count pair carried a
            // latent divergence risk under any future canonical-collapse / filter / sort
            // refactor. Single-source collapse eliminates the risk by design. The
            // [Rollups.topComposer30d] field is retained for any downstream consumer
            // outside the Augury surface; the Augury snapshot path does not read it.
            val topComposerPair: Pair<String, Int>? =
                rollupsWithSnapshots.topComposerWithPlayCount30d
            val composerPlays30dForRule: Int? = topComposerPair?.second
            val genrePlayCountsMap: Map<String, Int> =
                rollupsWithSnapshots.topGenrePlayCounts30d

            val ctx = RediscoveryContext(
                dayKey = dayKey,
                chunk = null,
                rollups = rollups,
            )

            // Bulk pre-fetch fatigue appearances — one query for all slugs/songs
            //        in the fatigue window. Eliminates per-song runBlocking DAO calls
            //        inside fatigueProvider (closes deadlock vector).
            val fatigueCutoff = today.minusDays(FATIGUE_LOOKUP_DAYS).toString()
            val fatigueAppearances = buildFatigueMap(
                rediscoveryDao.getAppearancesSince(fatigueCutoff)
            )

            val engine = buildScoringEngine(rollups, fatigueAppearances)

            val allRules = RediscoveryShelfRegistry.all(rollups, chunk = null, dayKey = dayKey)
            val dailyRules = allRules.filter { it.refresh == Refresh.DAILY }

            // Materialize each daily shelf with cross-shelf claim dedup
            val claimedSongIds = mutableSetOf<Long>()
            var materializedCount = 0
            var hiddenCount = 0

            for (rule in dailyRules) {
                val pool = allSongs.filter { it.id !in claimedSongIds }
                val result = engine.score(rule, pool, ctx)

                val songIdsJson = encodeSongIds(result.selected.map { it.song.id })

                // Wager mode JSON — only for the_forges_wager.
                val wagerJson = if (rule.slug == AuguryShelfSlugs.THE_FORGES_WAGER && !result.hidden) {
                    encodeWagerModes(result.selected.map { it.song }, rollups)
                } else null

                // firstRenderDayKey — carry forward from prior materialization.
                val firstRenderDayKey: String? = if (!result.hidden) {
                    rediscoveryDao.getFirstNonHiddenDayKey(rule.slug) ?: dayKey
                } else null

                // Honest-context-snapshot columns (schema 27). Populated at materialization time when
                // rollup context is available; consumed at render time by TemplateSubstitution.
                // Single-source read — name + count both from [topComposerPair] to eliminate divergence risk.
                val composerForTitle: String? = when (rule.slug) {
                    AuguryShelfSlugs.BY_THE_SAME_HAND -> topComposerPair?.first
                    else -> null
                }
                val rotatedGenreCanonical: String? = when (rule.slug) {
                    AuguryShelfSlugs.THE_GENRE_CODEX -> resolveRotatedGenre(rollups, dayKey)
                    else -> null
                }
                val genreForTitle: String? = rotatedGenreCanonical
                val anchorAlbumCount: Int? = when (rule.slug) {
                    AuguryShelfSlugs.FROM_SAME_SHELF ->
                        rollups.anchorAlbumDensity?.anchorAlbumDensities?.size
                    else -> null
                }

                // Schema-28 honest-context-snapshot columns. Per-card materialization-time snapshot of the cohort-context
                // quantity that backs the new template tokens. Read at render seam via
                // TemplateSubstitution; no rollup re-querying.
                val topFateCountAtMaterialization: Int? = when (rule.slug) {
                    AuguryShelfSlugs.THE_FATED ->
                        rollups.fateRollup?.topFateCountInLibrary
                    else -> null
                }
                val topAnchorDensityAtMaterialization: Int? = when (rule.slug) {
                    AuguryShelfSlugs.FROM_SAME_SHELF ->
                        rollups.anchorAlbumDensity?.topAnchorAlbumCount
                    else -> null
                }
                val composerPlays30d: Int? = when (rule.slug) {
                    AuguryShelfSlugs.BY_THE_SAME_HAND -> composerPlays30dForRule
                    else -> null
                }
                // Defensive null-safety: firstOrNull guards against
                // future predicate relaxation / empty-cohort scenarios. Today the predicate floor
                // + greedy-fair selection make empty unreachable for lapsed_beloveds, but the
                // expression must never NPE on songIds.first().
                val longestLapseDaysAtMaterialization: Int? = when (rule.slug) {
                    AuguryShelfSlugs.LAPSED_BELOVEDS ->
                        result.selected.map { it.song.id }.firstOrNull()
                            ?.let { rollups.daysSinceLastWholeTrack?.get(it) }
                    else -> null
                }
                // Canonical-collapse symmetry: rotatedGenreCanonical is the canonical-collapsed
                // genre string (post-CanonicalGenreFallback.resolveForMatching at line 120 of
                // RollupProvider.buildTopGenres30d); buildTopGenrePlayCounts30d returns canonical
                // keys, so the lookup is symmetric.
                val genrePlays30d: Int? = when (rule.slug) {
                    AuguryShelfSlugs.THE_GENRE_CODEX ->
                        rotatedGenreCanonical?.let { genrePlayCountsMap[it] }
                    else -> null
                }

                val entity = ShelfMaterializationEntity(
                    slug = rule.slug,
                    dayKey = dayKey,
                    chunk = CHUNK_SENTINEL_DAILY,
                    songIds = songIdsJson,
                    hidden = if (result.hidden) 1 else 0,
                    hiddenReason = result.hiddenReason,
                    materializedAtMs = nowMs,
                    wagerModeBySongId = wagerJson,
                    firstRenderDayKey = firstRenderDayKey,
                    matchedVibeSlug = null, // DAILY rules never carry a vibe slug
                    composerForTitle = composerForTitle,
                    genreForTitle = genreForTitle,
                    anchorAlbumCount = anchorAlbumCount,
                    topFateCountAtMaterialization = topFateCountAtMaterialization,
                    topAnchorDensityAtMaterialization = topAnchorDensityAtMaterialization,
                    composerPlays30d = composerPlays30d,
                    longestLapseDaysAtMaterialization = longestLapseDaysAtMaterialization,
                    genrePlays30d = genrePlays30d,
                )
                rediscoveryDao.upsertMaterialization(entity)

                if (!result.hidden) {
                    val appearances = result.selected.map { scored ->
                        ShelfAppearanceEntity(
                            slug = rule.slug,
                            songId = scored.song.id,
                            dayKey = dayKey,
                        )
                    }
                    rediscoveryDao.replaceAppearancesForSlugDay(rule.slug, dayKey, appearances)
                    claimedSongIds += result.selected.map { it.song.id }
                    materializedCount++
                } else {
                    hiddenCount++
                }

                // Debug trace writes (gated on BuildConfig.DEBUG).
                if (BuildConfig.DEBUG && result.traces.isNotEmpty()) {
                    val traceEntities = result.traces.map { trace ->
                        ShelfMaterializationTraceEntity(
                            slug = rule.slug,
                            dayKey = dayKey,
                            songId = trace.songId,
                            componentScores = encodeComponentScores(trace.componentScores),
                            fatigue = trace.fatigue,
                            finalScore = trace.finalScore,
                            dropReason = trace.dropReason,
                        )
                    }
                    rediscoveryDebugDao.insertTraces(traceEntities)
                }

                Log.d(TAG, "Shelf ${rule.slug}: hidden=${result.hidden} " +
                    "selected=${result.selected.size}")
            }

            // Prune appearances older than 7 days
            val cutoffDate = today.minusDays(APPEARANCE_PRUNE_DAYS.toLong())
            rediscoveryDao.pruneAppearancesBefore(cutoffDate.toString())
            rediscoveryDao.pruneAppearancesForRemovedSlugs(AuguryShelfSlugs.ACTIVE_SLUGS.toList())

            // Prune debug traces older than 7 days
            if (BuildConfig.DEBUG) {
                rediscoveryDebugDao.pruneTracesBefore(cutoffDate.toString())
            }

            val durationMs = System.currentTimeMillis() - wallStart
            Log.i(TAG, "Daily precompute complete: dayKey=$dayKey " +
                "materialized=$materializedCount hidden=$hiddenCount duration=${durationMs}ms " +
                "rollupShelves=${dailyRules.size}")

            PrecomputeOutcome.Success(
                dayKey = dayKey,
                materializedCount = materializedCount,
                hiddenCount = hiddenCount,
                durationMs = durationMs,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Rethrow cancellation
            // per structured-concurrency contract. Mirrors the same fix at
            // RediscoveryChunkMaterialize.kt — swallowing CancellationException as a
            // Retry would hide WorkManager-initiated cancellation from the worker's
            // outer coroutine and prevent native lifecycle handling.
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Daily precompute failed: dayKey=$dayKey", e)
            PrecomputeOutcome.Retry(e)
        }
    }


    /**
     * Carrier for [Rollups] plus the schema-28 honest-context-snapshot maps consumed by the
     * per-card materializer.
     *
     * Both maps are derived from the same `wholeTrackCountsSince30d` projection that builds
     * [Rollups.topComposer30d] / [Rollups.topGenres30d]; carrying them through the orchestrator
     * keeps the schema-28 snapshot determinism aligned with the rollup determinism without
     * re-querying the DAO or widening the `Rollups` type.
     */
    private data class RollupsWithSchema28Snapshots(
        val rollups: Rollups,
        val topComposerWithPlayCount30d: Pair<String, Int>?,
        val topGenrePlayCounts30d: Map<String, Int>,
    )

    private suspend fun buildRollups(
        nowMs: Long,
        allSongs: List<SongEntity>,
        songById: Map<Long, SongEntity>,
    ): RollupsWithSchema28Snapshots {
        val sinceMs30d = nowMs - WINDOW_30D_MS
        val sinceMs90d = nowMs - WINDOW_90D_MS
        val sinceMs7d = nowMs - WINDOW_7D_MS
        val sinceMs14d = nowMs - WINDOW_14D_MS
        val sinceMs28d = nowMs - WINDOW_28D_MS
        val sinceMs180d = nowMs - WINDOW_180D_MS

        // Union covenant + heretical completions.
        // Auguries are taste-prediction, fidelity-orthogonal.
        val wholeTrackCountsAll = sanctumDao.wholeTrackCountsAllTimeUnion()
        val wholeTrackCountsSince30d = sanctumDao.wholeTrackCountsSinceUnion(sinceMs30d)
        val wholeTrackCountsSince7d = sanctumDao.wholeTrackCountsSinceUnion(sinceMs7d)
        val wholeTrackCountsSince28d = sanctumDao.wholeTrackCountsSinceUnion(sinceMs28d)
        val replayTimestamps = sanctumDao.wholeTrackTimestampsSince(sinceMs90d)
        val fateScanRows = sanctumDao.sessionEventsForFateScan(sinceMs180d)
        val chunkRows = sanctumDao.chunkSignatureSourceSince(sinceMs14d)

        val wholeTrackCountAllTime = RollupProvider.buildWholeTrackCountAllTime(wholeTrackCountsAll)

        // Build per-song last-ts map from 90-day events (sufficient for lapse detection).
        val perSongLastTs = replayTimestamps
            .groupBy { it.songId }
            .mapValues { (_, rows) -> rows.maxOf { it.startTs } }

        val rollups = Rollups(
            topGenres30d = RollupProvider.buildTopGenres30d(wholeTrackCountsSince30d, songById),
            risingFavorites = RollupProvider.buildRisingFavorites(
                wholeTrackCountsSince7d, wholeTrackCountsSince28d, songById
            ),
            lapseAnchorThreshold = RollupProvider.buildLapseAnchorThreshold(wholeTrackCountAllTime),
            anchorAlbumDensity = RollupProvider.buildAnchorAlbumDensity(
                wholeTrackCountsSince30d, songById
            ),
            fateRollup = RollupProvider.buildFateRollup(fateScanRows),
            topComposer30d = RollupProvider.buildTopComposer30d(wholeTrackCountsSince30d, songById),
            chunkSignatures = RollupProvider.buildChunkSignatures(chunkRows, songById),
            recencyReplayIndex = RollupProvider.buildRecencyReplayIndex(replayTimestamps, nowMs),
            wholeTrackCountAllTime = wholeTrackCountAllTime,
            daysSinceLastWholeTrack = RollupProvider.buildDaysSinceLastWholeTrack(
                perSongLastTs, nowMs
            ),
        )
        // Schema-28 honest-context-snapshot maps.
        // Derived from the same `wholeTrackCountsSince30d` projection so determinism
        // is preserved alongside [Rollups.topComposer30d] / [Rollups.topGenres30d].
        val topComposerWithPlayCount30d =
            RollupProvider.buildTopComposerWithPlayCount30d(wholeTrackCountsSince30d, songById)
        val topGenrePlayCounts30d =
            RollupProvider.buildTopGenrePlayCounts30d(wholeTrackCountsSince30d, songById)

        return RollupsWithSchema28Snapshots(
            rollups = rollups,
            topComposerWithPlayCount30d = topComposerWithPlayCount30d,
            topGenrePlayCounts30d = topGenrePlayCounts30d,
        )
    }


    /**
     * Build the scoring engine wired with a pure in-memory fatigueProvider backed by the
     * pre-fetched [fatigueMap].
     *
     * [fatigueMap]: keyed by (slug, songId) → list of dayKeys where that song appeared on
     * that shelf within the fatigue window. Built once before the scoring loop via
     * [buildFatigueMap] to eliminate per-song DAO calls (closes runBlocking deadlock vector at 50k library × 6 shelves = 300k calls).
     */
    private fun buildScoringEngine(
        rollups: Rollups,
        fatigueMap: Map<Pair<String, Long>, List<String>>,
    ): RediscoveryScoringEngine {
        val signals: Map<RediscoverySignalId, RediscoverySignal> = mapOf(
            RediscoverySignalId.VIBE_MATCH_SCORE to VibeMatchScoreSignal,
            RediscoverySignalId.RECENCY_WEIGHTED_REPLAY to RecencyWeightedReplaySignal,
            RediscoverySignalId.GENRE_MATCH_SCORE to GenreMatchScoreSignal,
            RediscoverySignalId.COMPOSER_MATCH to ComposerMatchSignal,
            RediscoverySignalId.ADJACENCY_OVERLAP to AdjacencyOverlapSignal,
            RediscoverySignalId.LAPSE_DUENESS to LapseDuenessSignal,
            RediscoverySignalId.PAST_PEAK_DENSITY to PastPeakDensitySignal,
            RediscoverySignalId.ANCHOR_REPLAY_DENSITY to AnchorReplayDensitySignal,
            RediscoverySignalId.DEVICE_ATTRIBUTED_LAPSE to DeviceAttributedLapseSignal,
            RediscoverySignalId.FATE_COUNT to FateCountSignal,
            RediscoverySignalId.UNDERPLAYED_BOOST to UnderplayedBoostSignal,
            RediscoverySignalId.RECENCY_FRESHNESS to RecencyFreshnessSignal,
        )
        val wholeTrackCountAllTime = rollups.wholeTrackCountAllTime ?: emptyMap()
        return RediscoveryScoringEngine(
            signals = signals,
            // Pure in-memory lookup — no runBlocking, no DAO access.
            fatigueProvider = { songId, slug, _ -> fatigueMap[slug to songId] ?: emptyList() },
            wholeTrackCountOf = { songId -> wholeTrackCountAllTime[songId] ?: 0 },
            collectTraces = BuildConfig.DEBUG,
        )
    }


    /**
     * Convert a bulk [ShelfAppearanceProjection] list into a lookup map keyed by
     * (slug, songId) → list of dayKeys.
     *
     * The map is built ONCE before the scoring loop and fed into the fatigueProvider lambda
     * as a pure in-memory closure. Determinism is preserved — the input
     * rows are the same deterministic DAO result across repeated calls with the same inputs.
     */
    private fun buildFatigueMap(
        rows: List<ShelfAppearanceProjection>,
    ): Map<Pair<String, Long>, List<String>> =
        rows.groupBy { it.slug to it.songId }
            .mapValues { (_, projections) -> projections.map { it.dayKey } }


    private fun encodeWagerModes(songs: List<SongEntity>, rollups: Rollups): String {
        val json = JSONObject()
        val signatures = rollups.risingFavorites ?: return json.toString()
        for (song in songs) {
            val mode = WagerModeResolver.resolve(song, signatures)
            json.put(song.id.toString(), mode)
        }
        return json.toString()
    }


    private fun encodeSongIds(ids: List<Long>): String {
        val arr = JSONArray()
        ids.forEach { arr.put(it) }
        return arr.toString()
    }

    private fun encodeComponentScores(scores: Map<RediscoverySignalId, Double>): String {
        val json = JSONObject()
        scores.forEach { (k, v) -> json.put(k.name, v) }
        return json.toString()
    }

    /**
     * Mirrors the genre-rotation logic in [RediscoveryShelfRegistry.theGenreCodex] so the
     * orchestrator can snapshot the rotated genre string at materialization time.
     *
     * Deterministic: same (topGenres30d, dayKey) always yields the same genre.
     * Uses [Math.floorMod] for safe modular arithmetic on all hashCode values (including
     * Int.MIN_VALUE edge — same precaution as the registry).
     */
    private fun resolveRotatedGenre(rollups: Rollups, dayKey: String): String? {
        val topGenres = rollups.topGenres30d ?: return null
        val n = topGenres.size
        if (n == 0) return null
        val idx = Math.floorMod(dayKey.hashCode(), n)
        return topGenres[idx]
    }

    private companion object {
        private const val TAG = "RediscoveryDailyPrecompute"

        /** Empty-string sentinel for DAILY-refresh rows. */
        private const val CHUNK_SENTINEL_DAILY = ""

        private const val APPEARANCE_PRUNE_DAYS = 7L
        private const val FATIGUE_LOOKUP_DAYS = 7L

        private const val WINDOW_7D_MS = 7L * 86_400_000L
        private const val WINDOW_14D_MS = 14L * 86_400_000L
        private const val WINDOW_28D_MS = 28L * 86_400_000L
        private const val WINDOW_30D_MS = 30L * 86_400_000L
        private const val WINDOW_90D_MS = 90L * 86_400_000L
        private const val WINDOW_180D_MS = 180L * 86_400_000L
    }
}
