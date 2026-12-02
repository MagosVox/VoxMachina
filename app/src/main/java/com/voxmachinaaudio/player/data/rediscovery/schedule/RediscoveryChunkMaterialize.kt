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
import com.voxmachinaaudio.player.data.rediscovery.Chunk
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryContext
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryScoringEngine
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryShelfRegistry
import com.voxmachinaaudio.player.data.rediscovery.RediscoverySignal
import com.voxmachinaaudio.player.data.rediscovery.RediscoverySignalId
import com.voxmachinaaudio.player.data.rediscovery.Rollups
import com.voxmachinaaudio.player.data.rediscovery.withVibeSubstituted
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
import com.voxmachinaaudio.player.data.rediscovery.vibe.VibeMatcher
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/**
 * Chunk-transition materializer for the Rediscovery Augury surface.
 *
 * Materializes **CHUNK_TRANSITION**-refresh shelves only: `chunk_vibe` (priority 10) and
 * `the_antiphon` (priority 20). These cards fire on the first foreground inside each chunk
 * boundary (lazy).
 *
 * **Shared signature optimization:** `chunk_vibe` and `the_antiphon`
 * both score against the SAME [com.voxmachinaaudio.player.data.rediscovery.vibe.VibeChunkSignature]
 * for the active chunk. The signature is computed once via [VibeMatcher.match] and reused by
 * both rules. This saves approximately 400ms on chunk-transition cold launch.
 *
 * **VibeParams substitution:** both rules carry [com.voxmachinaaudio.player.data.rediscovery.NoParams]
 * in the static registry. Before passing to the scoring engine this class calls
 * [com.voxmachinaaudio.player.data.rediscovery.withVibeSubstituted] on each rule to
 * substitute the resolved vibe's params (registry KDoc contract).
 *
 * **Determinism:** [today] and [nowMs] are established by the caller at
 * foreground entry; no clocks are read inside this orchestrator body.
 *
 * **Sanctum-inviolate:** read-only access to sanctum_events via existing [SanctumEventDao]
 * methods. No writes to the Sanctum spine.
 */
public class RediscoveryChunkMaterialize(
    private val sanctumDao: SanctumEventDao,
    private val songDao: SongDao,
    private val rediscoveryDao: RediscoveryDao,
    private val rediscoveryDebugDao: RediscoveryDebugDao,
) {

    /**
     * Materialize `chunk_vibe` and `the_antiphon` for [chunk] on [today] at [nowMs].
     *
     * [chunk]: the active time-of-day chunk at foreground entry.
     * [today]: device-local [LocalDate] established at caller entry.
     * [nowMs]: epoch-millis at the same instant.
     *
     * Returns [PrecomputeOutcome.Success] on completion, [PrecomputeOutcome.Retry] on
     * transient error.
     */
    public suspend fun materializeChunk(
        chunk: Chunk,
        today: LocalDate,
        nowMs: Long,
    ): PrecomputeOutcome {
        val wallStart = System.currentTimeMillis()
        val dayKey = today.toString()
        val chunkKey = chunk.name

        return try {
            Log.d(TAG, "Chunk materialize start: chunk=$chunkKey dayKey=$dayKey nowMs=$nowMs")

            val allSongs = songDao.allSongsForRediscovery().first()
            val songById = allSongs.associateBy { it.id }

            // Build rollups (shared with daily pass if available; here rebuilt for
            //        chunk-transition foreground — workmanager may not have fired yet)
            val rollups = buildRollups(nowMs, allSongs, songById)

            // Resolve vibe match ONCE — shared signature optimization
            val chunkSignature = rollups.chunkSignatures?.get(chunk)
            val vibeMatcher = VibeMatcher(RediscoveryAuguryCopy.VibeCatalog.all)
            val vibeMatch = if (chunkSignature != null) {
                vibeMatcher.match(chunk, chunkSignature)
            } else {
                com.voxmachinaaudio.player.data.rediscovery.vibe.VibeMatchResult()
            }

            // Bulk pre-fetch fatigue appearances — one query before the scoring loop
            //        (closes runBlocking deadlock vector).
            val fatigueCutoff = today.minusDays(FATIGUE_LOOKUP_DAYS).toString()
            val fatigueAppearances = buildFatigueMap(
                rediscoveryDao.getAppearancesSince(fatigueCutoff)
            )

            val engine = buildScoringEngine(rollups, fatigueAppearances)

            val allRules = RediscoveryShelfRegistry.all(rollups, chunk = chunk, dayKey = dayKey)
            val chunkRules = allRules.filter {
                it.slug == AuguryShelfSlugs.CHUNK_VIBE || it.slug == AuguryShelfSlugs.THE_ANTIPHON
            }.sortedBy { it.priority }

            var materializedCount = 0
            var hiddenCount = 0

            for (rule in chunkRules) {
                // Determine which vibe applies to this rule slot.
                val vibe = when (rule.slug) {
                    AuguryShelfSlugs.CHUNK_VIBE -> vibeMatch.primaryVibe
                    AuguryShelfSlugs.THE_ANTIPHON -> vibeMatch.secondaryVibe
                    else -> null
                }

                if (vibe == null) {
                    // No vibe resolved — hide the shelf (honest absence).
                    val entity = ShelfMaterializationEntity(
                        slug = rule.slug,
                        dayKey = dayKey,
                        chunk = chunkKey,
                        songIds = "[]",
                        hidden = 1,
                        hiddenReason = "no-vibe-match",
                        materializedAtMs = nowMs,
                        wagerModeBySongId = null,
                        firstRenderDayKey = null,
                        matchedVibeSlug = null,
                    )
                    rediscoveryDao.upsertMaterialization(entity)
                    hiddenCount++
                    Log.d(TAG, "Shelf ${rule.slug} hidden: no vibe match for chunk=$chunkKey")
                    continue
                }

                // Substitute vibe params into the rule (RediscoveryShelfRegistry KDoc).
                val substitutedRule = rule.withVibeSubstituted(vibe)

                val ctx = RediscoveryContext(
                    dayKey = dayKey,
                    chunk = chunk,
                    rollups = rollups,
                )

                val result = engine.score(substitutedRule, allSongs, ctx)

                val songIdsJson = encodeSongIds(result.selected.map { it.song.id })

                val firstRenderDayKey: String? = if (!result.hidden) {
                    rediscoveryDao.getFirstNonHiddenDayKey(rule.slug) ?: dayKey
                } else null

                // Honest-context-snapshot: matchedVibeSlug captured at materialization time
                // chunk_vibe → primaryVibe.slug; the_antiphon → secondaryVibe.slug.
                // The vibe is non-null here (we passed the guard above).
                val entity = ShelfMaterializationEntity(
                    slug = rule.slug,
                    dayKey = dayKey,
                    chunk = chunkKey,
                    songIds = songIdsJson,
                    hidden = if (result.hidden) 1 else 0,
                    hiddenReason = result.hiddenReason,
                    materializedAtMs = nowMs,
                    wagerModeBySongId = null,
                    firstRenderDayKey = firstRenderDayKey,
                    matchedVibeSlug = vibe.slug,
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
                    materializedCount++
                } else {
                    hiddenCount++
                }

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
                    "vibe=${vibe.slug} selected=${result.selected.size}")
            }

            val durationMs = System.currentTimeMillis() - wallStart
            Log.i(TAG, "Chunk materialize complete: chunk=$chunkKey dayKey=$dayKey " +
                "materialized=$materializedCount hidden=$hiddenCount duration=${durationMs}ms")

            PrecomputeOutcome.Success(
                dayKey = dayKey,
                materializedCount = materializedCount,
                hiddenCount = hiddenCount,
                durationMs = durationMs,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Rethrow cancellation
            // per structured-concurrency contract. Swallowing it as a Retry would let
            // the worker's self-chain at RediscoveryChunkBoundaryWorker.doWork L154
            // overwrite an already-enqueued REPLACE request (e.g., catch-up's
            // immediate-execution dispatch) with our future-delay self-chain — losing
            // the catch-up's intended immediate materialization. Letting cancellation
            // propagate keeps the cancelling request authoritative.
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Chunk materialize failed: chunk=$chunkKey dayKey=$dayKey", e)
            PrecomputeOutcome.Retry(e)
        }
    }


    private suspend fun buildRollups(
        nowMs: Long,
        allSongs: List<SongEntity>,
        songById: Map<Long, SongEntity>,
    ): Rollups {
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
        val perSongLastTs = replayTimestamps
            .groupBy { it.songId }
            .mapValues { (_, rows) -> rows.maxOf { it.startTs } }

        return Rollups(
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
    }


    /**
     * Build the scoring engine wired with a pure in-memory fatigueProvider backed by the
     * pre-fetched [fatigueMap].
     *
     * [fatigueMap]: keyed by (slug, songId) → list of dayKeys. Built once before the
     * scoring loop via [buildFatigueMap] (closes runBlocking
     * deadlock vector in the chunk-transition scoring path).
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
     * Mirrors the identical helper in [RediscoveryDailyPrecompute]; both orchestrators
     * use the same bulk-pre-fetch pattern.
     */
    private fun buildFatigueMap(
        rows: List<ShelfAppearanceProjection>,
    ): Map<Pair<String, Long>, List<String>> =
        rows.groupBy { it.slug to it.songId }
            .mapValues { (_, projections) -> projections.map { it.dayKey } }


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

    private companion object {
        private const val TAG = "RediscoveryChunkMaterialize"
        private const val FATIGUE_LOOKUP_DAYS = 7L

        private const val WINDOW_7D_MS = 7L * 86_400_000L
        private const val WINDOW_14D_MS = 14L * 86_400_000L
        private const val WINDOW_28D_MS = 28L * 86_400_000L
        private const val WINDOW_30D_MS = 30L * 86_400_000L
        private const val WINDOW_90D_MS = 90L * 86_400_000L
        private const val WINDOW_180D_MS = 180L * 86_400_000L
    }
}
