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

package com.voxmachinaaudio.player.data.db.sanctum

import androidx.annotation.VisibleForTesting
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.voxmachinaaudio.player.data.db.NARROW_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.SANCTUM_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.TEXT_KEYSET_START
import com.voxmachinaaudio.player.data.db.drainKeyset
import com.voxmachinaaudio.player.data.db.drainKeysetBy
import kotlinx.coroutines.flow.Flow

/**
 * DAO over the event-log spine.
 *
 * Question-driven query surface. Consumers (writer, reader, viewmodel) bind
 * these directly; no facade layer wraps them.
 *
 * The change-ticker query ([observeChangeTicker]) is the universal read-side
 * invalidation signal — Room's [androidx.room.InvalidationTracker] fires
 * on any write (INSERT or DELETE) against `sanctum_events`, so any reader
 * that combines on the ticker sees all writes. The writer's mutation
 * discipline is otherwise insert-only outside three declared delete paths:
 * (1) archive restore (full table replace under user-confirmed SAF import),
 * (2) startup dedup (one-shot scrub of duplicate axis close-rows produced by
 * an earlier `advanceAxis` suspend-before-remove race),
 * (3) [debugDeleteReliquariumSentinel] — DEBUG-TEST-ONLY re-arm delete that
 * removes the `axis='one_shot' value='reliquarium_traced'` sentinel so the
 * reliquarium join puzzle can be retested without a fresh install; compile-time-
 * stripped from release builds (sole call path guards on `BuildConfig.DEBUG`).
 * The ticker fires correctly on (2) and (3) — consumers recompute against
 * updated data immediately; the Tributary screen and [reliquariumUnlockedFlow]
 * correct on the next emission cycle.
 */
@Dao
interface SanctumEventDao {


    @Insert
    suspend fun insert(row: SanctumEventEntity)

    /**
     * Batch insert. REPLACE conflict strategy is inert under current callers
     * because every row is constructed with `id = 0L` and the column is
     * `autoGenerate = true` — no PK collision is possible, so REPLACE never
     * fires. The strategy is preserved for symmetry with
     * [SanctumArchiveDao.insertAllEvents] (the import-side restore path)
     * and as defensive posture against a future caller that passes
     * non-zero `id`s.
     *
     * If such a caller is added, REPLACE will silently clobber any existing rows
     * whose ids collide with the incoming batch. That caller MUST be evaluated
     * against the event-log append-only contract before merging — the spine is
     * monotonic-append by design and silent overwrite would violate the invariant
     * `dao.observeChangeTicker()` reducers rely on.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<SanctumEventEntity>)


    @Query("SELECT COUNT(*) FROM sanctum_events")
    fun observeChangeTicker(): Flow<Long>


    @Query("SELECT MAX(intValue) FROM sanctum_events WHERE axis = :axis")
    suspend fun maxIntValueForAxis(axis: String): Long?


    /**
     * Every whole-track session row, `startTs` ascending (the streak reducers walk it in time order).
     * Read as [selectSessionsPage] pages in `id` order ([drainKeyset]), then sorted by `startTs`
     * (stable, so equal `startTs` keep `id` order, as the former `ORDER BY startTs ASC` scan did).
     */
    suspend fun selectAllSessions(): List<SessionRow> =
        drainKeyset(NARROW_PAGE_SIZE, { it.id }, ::selectSessionsPage)
            .map { it.row }
            .sortedBy { it.startTs }

    /** One bounded page of [selectAllSessions]: the rows after [afterId] in `id` order. */
    @Query(
        "SELECT id, startTs, endTs, intValue FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' AND id > :afterId " +
            "ORDER BY id LIMIT :limit"
    )
    suspend fun selectSessionsPage(afterId: Long, limit: Int): List<SessionPageRow>

    @Query(
        "SELECT startTs, endTs, intValue FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' " +
            "ORDER BY startTs DESC LIMIT :limit"
    )
    suspend fun selectRecentSessions(limit: Int): List<SessionRow>


    /**
     * Every fidelity row, `startTs` ascending (the vigil reducer walks it in time order). Read as
     * [selectFidelityPage] pages in `id` order ([drainKeyset]), then sorted by `startTs` (stable, so
     * equal `startTs` keep `id` order).
     */
    suspend fun selectAllFidelityRows(): List<FidelityRow> =
        drainKeyset(NARROW_PAGE_SIZE, { it.id }, ::selectFidelityPage)
            .map { it.row }
            .sortedBy { it.startTs }

    /** One bounded page of [selectAllFidelityRows]: the rows after [afterId] in `id` order. */
    @Query(
        "SELECT id, startTs, endTs, value FROM sanctum_events " +
            "WHERE axis = 'fidelity' AND id > :afterId ORDER BY id LIMIT :limit"
    )
    suspend fun selectFidelityPage(afterId: Long, limit: Int): List<FidelityPageRow>


    /** bp_path — sum of audible time while rendered at BIT_PERFECT fidelity. */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'fidelity' AND value = :fidelity"
    )
    suspend fun sumDurationWhereFidelityEq(fidelity: String): Long

    /** tempered_hand — sum of audible time across the two LOSSLESS_PROCESSING* values. */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'fidelity' AND value IN ('LOSSLESS_PROCESSING', 'LOSSLESS_PROCESSING_ATT')"
    )
    suspend fun sumDurationTemperedHand(): Long

    /** native_wire — sum of audible time on the DSD_NATIVE render route (strict subset of bp_path). */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'render_route' AND value = 'DSD_NATIVE'"
    )
    suspend fun sumDurationNativeDsd(): Long

    /**
     * pulse_density — sum across any DSD-domain render route (DSD_NATIVE + DSD_DOP + DSD_MODULATED:
     * the modulated wire is pulse-density).
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'render_route' AND value IN ('DSD_NATIVE', 'DSD_DOP', 'DSD_MODULATED')"
    )
    suspend fun sumDurationPulseDensity(): Long

    /**
     * The modulated-DSD axis feeder audible time on the
     * `DSD_MODULATED` render route. A query over the existing `render_route` axis - no schema
     * change, no new axis row. Never feeds `native_wire` (which sums `DSD_NATIVE` alone, a strict
     * subset of bp_path) and never Tailored (`fidelity = 'DSP_ACTIVE'`; the modulated tier is its
     * own value, `DSD_MODULATED`). Its ladder (names, ranks, copy) is the Modulated Wire axis (`LaurelCatalog.modulatedWire`), which this query feeds.
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'render_route' AND value = 'DSD_MODULATED'"
    )
    suspend fun sumDurationModulatedDsd(): Long

    /** cold_start — count of distinct calendar days with any audible activity. */
    @Query(
        "SELECT COUNT(DISTINCT dayKey) FROM sanctum_events WHERE axis = 'fidelity'"
    )
    suspend fun countDistinctAudibleDays(): Int

    /** dawn — audible time between localHour 4..7 inclusive. */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'fidelity' AND localHour BETWEEN 4 AND 7"
    )
    suspend fun sumDurationDawnHours(): Long

    /** witching_hour — audible time between localHour 0..3 inclusive. */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'fidelity' AND localHour BETWEEN 0 AND 3"
    )
    suspend fun sumDurationWitchingHours(): Long

    /** the_vessels — distinct DAC device count over the device-axis rows. */
    @Query(
        "SELECT COUNT(DISTINCT deviceKey) FROM sanctum_events " +
            "WHERE axis = 'device' AND deviceKey IS NOT NULL"
    )
    suspend fun countDistinctDeviceKey(): Int

    /** high_res_truth — audible time on bit-depth ≥ 24. */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'bitdepth' AND CAST(value AS INTEGER) >= 24"
    )
    suspend fun sumDurationHighResTruth(): Long

    /** Generic ui_gesture count (verifiable_chain, codex_machina). */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events " +
            "WHERE axis = 'ui_gesture' AND value = :value"
    )
    suspend fun countUiGesture(value: String): Int

    /**
     * the_tailored — audible time while the chain renders at DSP_ACTIVE fidelity.
     *
     * Sums the `fidelity='DSP_ACTIVE'` bucket rather than `axis='eq'` rows with
     * `value IN ('ACTIVE', 'GAIN_STAGING_ONLY')`: the `eq` axis is NOT bounded by
     * `fidelity` intervals within a session. `fidelity` closes on render-null
     * (inter-track gaps, DAC reconnect, decoder buffer refill); `eq` only closes
     * when `EqStatus` changes. `EqStatus` reflects engine config rather than signal
     * flow, so it persists across track changes — an open `eq` interval spans every
     * non-render gap WITHIN an un-paused session, while the corresponding `fidelity`
     * axis splits into two intervals with a gap between them. Summing `eq` therefore
     * accumulates more duration than total audible time. This is live writer
     * behavior: `SanctumWriter.closeAllOpenAxisIntervals` on pause + session-completion
     * fires correctly; the leak is in the inter-event span WITHIN a session where
     * render goes null but EqStatus does not change.
     *
     * Reading the `fidelity='DSP_ACTIVE'` bucket — the same source the Witnessed
     * Audible DSP-Active row uses — bounds Tailored by audible time by construction,
     * matching the family shape of `bp_path` and `tempered_hand` (both
     * `axis='fidelity'` partitioned by value). The semantic is "any DSP active"; the
     * listener cohort dominantly experiences DSP-active via EQ.
     *
     * **Forward watch — the `eq` axis still leaks in the writer.** No current
     * consumer reads `eq`, so the bleed is invisible to displayed metrics, but the
     * spine accumulates `eq`-axis duration > `fidelity`-axis duration on every play
     * session. Any future consumer of the `eq` axis for an hours-bounded metric
     * would need the same anchor-on-fidelity fix OR a writer-side `eq`
     * close-on-render-null.
     *
     * No other duration-aggregated laurel consumer replicates this pattern;
     * `render_route` and `bitdepth` both propagate null when render/source
     * goes null (`computeRenderRoute(null) = null`; `diag.source?.bitDepth`
     * returns null when source is null), closing their intervals at the same
     * instants as fidelity. The `eq` axis is the only one with this inter-gap
     * span behavior, and only because `EqStatus` tracks engine config rather
     * than signal flow.
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'fidelity' AND value = 'DSP_ACTIVE'"
    )
    suspend fun sumDurationTailored(): Long

    /**
     * convolvers_tail — count of whole-track sessions with convolver-active bit set.
     *
     * The raw `2` literal corresponds to
     * [com.voxmachinaaudio.player.data.sanctum.CONVOLVER_BIT] (= `1L shl 1`).
     * Room's `@Query` does not accept Kotlin top-level `const val` references in
     * the SQL string, so the bit is duplicated as a literal here. If `CONVOLVER_BIT`
     * is ever moved or its value changed in `SanctumLaurelReducers.kt`, this query
     * MUST be updated in lockstep — there is no compile-time link.
     */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' AND (intValue & 2) = 2"
    )
    suspend fun countConvolverWholeTracks(): Int

    /** the_storm — total fault count. */
    @Query("SELECT COUNT(*) FROM sanctum_events WHERE axis = 'fault'")
    suspend fun countFaults(): Int

    /** the_catalog — max library scan total observed. */
    @Query(
        "SELECT MAX(intValue) FROM sanctum_events WHERE axis = 'library_scan_total'"
    )
    suspend fun maxLibraryScanTotal(): Long?


    /** ten_taps first-grant timestamp (null if never tapped). */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'ui_gesture' AND value = 'ten_taps'"
    )
    suspend fun firstTenTapsTs(): Long?


    @Query(
        "SELECT songId AS id, COUNT(*) AS plays FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' AND songId IS NOT NULL " +
            "GROUP BY songId ORDER BY plays DESC LIMIT :limit"
    )
    suspend fun topSongs(limit: Int): List<IdCountRow>

    /**
     * Most-recently-played distinct songIds, newest first.
     *
     * Feeds [com.voxmachinaaudio.player.data.loudness.scan.BackfillOrderingCascade]'s
     * played-neighborhood promotion — the caller resolves each returned
     * songId's album/artist/canonicalLocation siblings (via
     * [com.voxmachinaaudio.player.data.db.SongDao.songIdsByAlbum] /
     * [com.voxmachinaaudio.player.data.db.SongDao.songIdsByNormalizedArtist] /
     * [com.voxmachinaaudio.player.data.db.SongDao.songIdsByCanonicalLocation])
     * and feeds those into
     * [com.voxmachinaaudio.player.data.loudness.scan.BackfillOrderingCascade.PlayedNeighborhoodInputs].
     * `DISTINCT` + `ORDER BY MAX(startTs) DESC` — a track played five times
     * contributes ONE entry at its most-recent play's recency rank, not five
     * duplicate entries (the cascade's own neighbor-resolution loop would
     * otherwise re-fetch the identical sibling set five times for no benefit).
     */
    @Query(
        "SELECT songId FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' AND songId IS NOT NULL " +
            "GROUP BY songId ORDER BY MAX(startTs) DESC LIMIT :limit"
    )
    suspend fun recentlyPlayedSongIds(limit: Int): List<Long>

    /**
     * Top-N albums by whole-track return count, WITH the forward-denormalized display
     * string stamped on the rows.
     *
     * **TEST-ONLY.** Production does not call
     * this: [computeRefrainState][com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel]
     * fetches the UN-LIMITED [allAlbumGroups] and applies remap+merge+floor+sort+take-N in
     * Kotlin (merge-before-limit — a split history/forward pair must be summed BEFORE the
     * top-N cut). This method is retained solely because the `SanctumEventDaoTest`
     * `topAlbums_*` cases pin the SQL `LIMIT` + `ORDER BY plays DESC` + `MAX(...)` grouping
     * semantics directly; [allAlbumGroups] has neither the `LIMIT` nor the ordering, so it
     * cannot stand in for those assertions. Do NOT wire this into a production read path.
     *
     * **Forwarding seam (load-bearing):** the stored `albumDisplayName` /
     * `albumDisplayArtist` columns live on individual `sanctum_events` rows, but the
     * Refrain groups by `albumId`. This query surfaces the display via `MAX(...)` over
     * each group so [computeRefrainState][com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel]
     * can resolve display from the STORED string — surviving a future re-key that
     * orphans the frozen `albumId` — instead of a live join via
     * `findFirstSongByAlbumId(albumId)` (which vanishes for a re-split cohort).
     *
     * **Constant-within-group BY CONSTRUCTION (the contract MAX depends on).** Both
     * `albumDisplayName` and `albumDisplayArtist` are stamped by the writer from the
     * SAME `(album, albumArtist ?? artist)` components that derive the `albumId` hash
     * (`FilesystemScanPolicy.syntheticAlbumId`, keyed on `album + U+001F +
     * (albumArtist ?? artist)`; and the stamp mirror at
     * `SanctumWriter` TrackInfo construction). Because `albumId` is a pure function of
     * exactly those two components, every row sharing an `albumId` necessarily carries
     * IDENTICAL display strings — so `MAX(...)` over the group returns that single
     * constant. There is no cross-row aggregation hazard: MAX(displayName) and
     * MAX(displayArtist) cannot resolve against different rows, because within a group
     * there is only one distinct value of each. (The display-artist is deliberately identity-sourced, never the RAW per-track `artist`,
     * which varies within a compilation's shared-`albumArtist` group and would let the two
     * independent MAXes mix "title from row X — artist from row Y".)
     *
     * `MAX` also skips SQL NULLs (rows written before the display stamp existed), preferring a present stamp when the
     * group straddles that boundary. `displayName` is null only when EVERY row in the
     * group predates the stamp — the cohort that [computeRefrainState] resolves via
     * live-join fallback, then null-drops (never misattributes).
     */
    @Query(
        "SELECT albumId AS id, COUNT(*) AS plays, " +
            "MAX(albumDisplayName) AS displayName, MAX(albumDisplayArtist) AS displayArtist " +
            "FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' AND albumId IS NOT NULL " +
            "GROUP BY albumId ORDER BY plays DESC LIMIT :limit"
    )
    @VisibleForTesting
    suspend fun topAlbums(limit: Int): List<AlbumRefrainRow>

    /**
     * ALL whole-track album groups, UN-LIMITED — the merge-before-limit source for the
     * album Refrain.
     *
     * **Why un-limited (load-bearing).** [topAlbums] applies `LIMIT :limit` at the SQL
     * layer, cutting groups by the FROZEN `albumId` before Kotlin can remap+merge them.
     * After the album re-key a single album's history can straddle two frozen ids — a
     * positive pre-update OS id and a negative post-update synthetic id — each below the
     * top-N cut individually but ranking IN once summed. [computeRefrainState][com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel]
     * therefore remaps the positive OS ids onto their current synthetic ids (via the
     * live `songs.albumArtUri` osId map), MERGES the groups, applies the floor, sorts by
     * merged plays, and takes top-N — all in Kotlin. That merge MUST see the full group
     * set, so this query does not limit.
     *
     * Cardinality is one row per distinct frozen `albumId`, NOT per play, and the result is read
     * as [albumGroupsPage] pages of [SANCTUM_PAGE_SIZE] groups, so no statement's cursor refills
     * however many albums were played. Same projection + constant-within-group `MAX` contract as
     * [topAlbums]; see its KDoc for the coherence guarantee. Each page re-scans the qualifying rows after its cursor to group them, so a drain costs pages times that scan.
     */
    @Query(
        "SELECT albumId AS id, COUNT(*) AS plays, " +
            "MAX(albumDisplayName) AS displayName, MAX(albumDisplayArtist) AS displayArtist " +
            "FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' AND albumId IS NOT NULL AND albumId > :afterId " +
            "GROUP BY albumId ORDER BY albumId LIMIT :limit"
    )
    suspend fun albumGroupsPage(afterId: Long, limit: Int): List<AlbumRefrainRow>

    /** Every album group, read as [albumGroupsPage] pages in `albumId` order ([drainKeyset]). */
    suspend fun allAlbumGroups(): List<AlbumRefrainRow> =
        drainKeyset(SANCTUM_PAGE_SIZE, { it.id }, ::albumGroupsPage)

    /**
     * ALL whole-track song-fingerprint groups, UN-LIMITED — the merge-before-limit
     * source for the song-axis Refrain.
     *
     * **Why fingerprint, not songId (the load-bearing difference from [topSongs]).**
     * `topSongs` groups by the FROZEN `songId` column, which orphans wholesale on an
     * archive restore, a MediaStore re-index, or a file move — every historical row
     * strands on an id the new device/scan never assigned. Grouping instead by the
     * stamped [SanctumEventEntity.songFingerprint] (a deterministic function of stable
     * tag/duration fields, immune to id churn) is what
     * [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel.computeSongRefrain]
     * resolves against the CURRENT `logical_song` / `song_logical_membership` state, in
     * Kotlin, AFTER this un-limited fetch — same merge-before-limit shape as
     * [allAlbumGroups].
     *
     * **Un-limited (same rationale as [allAlbumGroups]):** the ambiguity/recency
     * resolution in Kotlin needs the full group set before any floor/sort/take-N cut.
     * One row per DISTINCT fingerprint, not per play, read in bounded pages ([songFingerprintGroupsPage],
     * [NARROW_PAGE_SIZE] groups). Each page re-scans the qualifying rows after its cursor to group them, so a drain costs pages times that scan.
     *
     * Rows with a null `songFingerprint` (history written before the fingerprint stamp) are excluded — they
     * carry no stable anchor to resolve against and are accepted loss (forward-only).
     */
    @Query(
        "SELECT songFingerprint AS fingerprint, COUNT(*) AS plays " +
            "FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' AND songFingerprint IS NOT NULL " +
            "AND songFingerprint > :afterFingerprint " +
            "GROUP BY songFingerprint ORDER BY songFingerprint LIMIT :limit"
    )
    suspend fun songFingerprintGroupsPage(afterFingerprint: String, limit: Int): List<SongFingerprintCountRow>

    /**
     * Every song fingerprint group, read as [songFingerprintGroupsPage] pages in fingerprint order
     * ([drainKeysetBy]). A stamped fingerprint is `title|artist|duration bucket`, never empty, so the
     * empty-string seed sorts below every one.
     */
    suspend fun allSongFingerprintGroups(): List<SongFingerprintCountRow> =
        drainKeysetBy(NARROW_PAGE_SIZE, TEXT_KEYSET_START, { it.fingerprint }, ::songFingerprintGroupsPage)

    /**
     * Batched (songFingerprint, songId, matchCount, recencyTs) candidate rows for the
     * song-axis Refrain resolver — one SQL join across every fingerprint currently
     * present in the Sanctum spine, NOT a per-fingerprint round trip.
     *
     * **What each row means.** For a distinct stamped `songFingerprint`, join to every
     * `logical_song` row whose `fingerprint` column equals it, then to every CURRENT
     * `song_logical_membership` row for that `logical_song`. [matchCount] is the count
     * of DISTINCT `logical_song` rows matching the fingerprint (constant across all
     * rows sharing a fingerprint) — the resolver drops the fingerprint entirely when
     * this is `> 1` (the listener has SPLIT two same-fingerprint groups,
     * [com.voxmachinaaudio.player.data.db.LogicalSongEntity] KDoc; never re-merge
     * what was sundered). [recencyTs] is `MAX(startTs)` among `sanctum_events` rows
     * that carry BOTH this exact `songFingerprint` AND this exact `songId` — the
     * resolver picks the CURRENT member with the highest [recencyTs] as the group's
     * representative songId (recency, NOT a string/numeric `MAX` on the fingerprint or
     * songId itself — `songId` is not a deterministic function of the fingerprint, so a
     * non-recency tiebreak can pick a member that no longer reflects the most recently
     * observed mapping; the album axis's group-constancy proof does NOT port here).
     * `IFNULL(...,0)` covers the structurally-impossible-but-defensive case of a
     * membership row with no matching event (recencyTs 0 sorts last, never crashes the
     * Kotlin-side `maxByOrNull`).
     *
     * One row per (distinct fingerprint × its `logical_song` matches × current member),
     * scoped to `logical_song`/`song_logical_membership` cardinality (one row per physical
     * song), not `sanctum_events` cardinality (one row per play); read in bounded pages
     * ([songFingerprintRecencyCandidatesPage]).
     */
    @Query(
        "SELECT ls.fingerprint AS fingerprint, slm.songId AS songId, " +
            "(SELECT COUNT(*) FROM logical_song ls2 WHERE ls2.fingerprint = ls.fingerprint) " +
            "  AS matchCount, " +
            "IFNULL((SELECT MAX(se.startTs) FROM sanctum_events se " +
            "  WHERE se.axis = 'session' AND se.value = 'whole_track' " +
            "  AND se.songFingerprint = ls.fingerprint AND se.songId = slm.songId), 0) " +
            "  AS recencyTs " +
            "FROM logical_song ls " +
            "JOIN song_logical_membership slm ON slm.logicalSongId = ls.id " +
            "WHERE ls.fingerprint IN (" +
            "  SELECT DISTINCT ls3.fingerprint FROM logical_song ls3 " +
            "  JOIN song_logical_membership slm3 ON slm3.logicalSongId = ls3.id " +
            "  WHERE ls3.fingerprint > :afterFingerprint " +
            "  AND ls3.fingerprint IN (" +
            "    SELECT songFingerprint FROM sanctum_events " +
            "    WHERE axis = 'session' AND value = 'whole_track' AND songFingerprint IS NOT NULL" +
            "  ) " +
            "  ORDER BY ls3.fingerprint LIMIT :limit" +
            ") " +
            "ORDER BY ls.fingerprint, slm.songId"
    )
    suspend fun songFingerprintRecencyCandidatesPage(afterFingerprint: String, limit: Int): List<SongFingerprintCandidateRow>

    /**
     * Every candidate row, read as [songFingerprintRecencyCandidatesPage] pages in fingerprint order
     * ([drainKeysetBy]). A page is every candidate row of the next [SANCTUM_PAGE_SIZE] fingerprints
     * that have a member and a whole-track play, so a fingerprint's rows are never split across pages
     * and every fingerprint a page names has at least one row. A page is N fingerprints, not N rows:
     * the schema does not bound the rows per fingerprint, the bound is the fingerprint's member count
     * (the logical song's members), so a page holds [SANCTUM_PAGE_SIZE] x that count rows, about 0.15 KB
     * each (four columns and one fingerprint), and stays under half a window while a fingerprint
     * averages fewer than about six members. A page of fewer than [SANCTUM_PAGE_SIZE] fingerprints is the
     * last, which is how the drain ends.
     */
    suspend fun songFingerprintRecencyCandidates(): List<SongFingerprintCandidateRow> =
        drainKeysetBy(SANCTUM_PAGE_SIZE, TEXT_KEYSET_START, { it.fingerprint }, ::songFingerprintRecencyCandidatesPage)


    /**
     * Earliest stamped whole-track timestamp for a song [fingerprint] — the
     * "Held by the Engine since …" moment for a loss-ledger row.
     *
     * Returns `MIN(startTs)` over `axis='session' value='whole_track'` rows whose
     * [SanctumEventEntity.songFingerprint] equals [fingerprint], or `null` if no
     * such row exists (the song was never played under the stable-anchor stamp, or
     * only under earlier history whose `songFingerprint` is null and thus
     * excluded). A null result is expected: the ledger row's "Held since"
     * sub-clause simply drops — no first-held date is fabricated.
     *
     * Read-only. Adds no column and touches no table — the Sanctum schema stays
     * inviolate; this consumes the existing spine.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' AND songFingerprint = :fingerprint"
    )
    suspend fun firstHeldTsForFingerprint(fingerprint: String): Long?

    @Query(
        "SELECT artistId AS id, COUNT(*) AS plays FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' AND artistId IS NOT NULL " +
            "GROUP BY artistId ORDER BY plays DESC LIMIT :limit"
    )
    suspend fun topArtists(limit: Int): List<StringCountRow>

    @Query(
        "SELECT value AS bucket, IFNULL(SUM(endTs - startTs), 0) AS totalMs FROM sanctum_events " +
            "WHERE axis = :axis GROUP BY value"
    )
    suspend fun durationHistogramByAxis(axis: String): List<BucketDurationRow>


    /** session_start count — denominator on "X of Y tracks heard whole". */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events WHERE axis = 'session_start'"
    )
    suspend fun countSessionStarts(): Int

    /** Most-recent display name observed for a DAC; null if the device-name axis is empty. */
    @Query(
        "SELECT value FROM sanctum_events " +
            "WHERE axis = 'device_name' AND deviceKey = :deviceKey " +
            "ORDER BY startTs DESC LIMIT 1"
    )
    suspend fun mostRecentDeviceNameFor(deviceKey: String): String?



    /** Total audible-ms across every fidelity row. Drives `LaurelInputSnapshot.totalAudibleMs` + the empty-gate. */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'fidelity'"
    )
    suspend fun sumAllFidelityDurationMs(): Long

    /** Whole-track session count — denominator of `tracksHeardWhole` + numerator of the_tail. */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track'"
    )
    suspend fun countWholeTrackSessions(): Long

    /**
     * Latest observed `intValue` for the given library-scan axis
     * (`library_scan_total`, `library_scan_lossless_ratio`, `library_scan_dsd_ratio`).
     * Caller supplies the axis name; returns null if no scan row exists.
     */
    @Query(
        "SELECT intValue FROM sanctum_events " +
            "WHERE axis = :axis ORDER BY startTs DESC LIMIT 1"
    )
    suspend fun latestLibraryScanIntValueForAxis(axis: String): Long?

    /** Distinct DAC keys seen on the `device` axis — drives the per-DAC card iteration. */
    @Query(
        "SELECT DISTINCT deviceKey FROM sanctum_events " +
            "WHERE axis = 'device' AND deviceKey IS NOT NULL"
    )
    suspend fun distinctDeviceKeys(): List<String>

    /**
     * First (earliest) bind timestamp for this DAC on the `axis='device'`
     * intervals. Scoping to `axis='device'` is intentional: device_name
     * rename events also carry this `deviceKey` and would otherwise drift
     * the window.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'device' AND deviceKey = :deviceKey"
    )
    suspend fun firstObservedTsForDeviceKey(deviceKey: String): Long?

    /**
     * Last (most recent) bind timestamp for this DAC on the `axis='device'`
     * intervals. See [firstObservedTsForDeviceKey] for the scoping rationale —
     * device_name rename intervals would otherwise push "last bound" forward
     * after audible activity stopped.
     */
    @Query(
        "SELECT MAX(endTs) FROM sanctum_events " +
            "WHERE axis = 'device' AND deviceKey = :deviceKey"
    )
    suspend fun lastObservedTsForDeviceKey(deviceKey: String): Long?


    /** Per-DAC Native-DSD audible-ms — Vessel of the Native Wire ladder. */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'render_route' AND value = 'DSD_NATIVE' AND deviceKey = :deviceKey"
    )
    suspend fun sumNativeDsdDurationForDeviceKey(deviceKey: String): Long

    /**
     * Per-DAC Modulated-DSD audible-ms - Vessel of the Modulated Wire. `DSD_MODULATED` alone: never
     * the native or DoP hours (those feed the Native Wire), and never a schema change (existing
     * `render_route` rows, scoped by `deviceKey`).
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'render_route' AND value = 'DSD_MODULATED' AND deviceKey = :deviceKey"
    )
    suspend fun sumModulatedDsdDurationForDeviceKey(deviceKey: String): Long

    /**
     * Per-DAC DSD-domain audible-ms (DSD_NATIVE + DSD_DOP + DSD_MODULATED) — numerator of the
     * Vessel of the Pulse-Density ratio ladder (the modulated wire is pulse-density).
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'render_route' AND value IN ('DSD_NATIVE', 'DSD_DOP', 'DSD_MODULATED') " +
            "AND deviceKey = :deviceKey"
    )
    suspend fun sumDsdDurationForDeviceKey(deviceKey: String): Long

    /** Per-DAC hi-res audible-ms (bit-depth ≥24) — Vessel of the High-Resolution Truth. */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'bitdepth' AND CAST(value AS INTEGER) >= 24 " +
            "AND deviceKey = :deviceKey"
    )
    suspend fun sumHiResDurationForDeviceKey(deviceKey: String): Long

    /**
     * Per-DAC bind-interval count over the `axis='device'` rows. One row per
     * bind episode (open-close). Used by The Returned (multi-bind + tenure).
     */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events " +
            "WHERE axis = 'device' AND deviceKey = :deviceKey"
    )
    suspend fun bindCountForDeviceKey(deviceKey: String): Long

    /**
     * The `deviceKey` of the earliest-ever-bound DAC on the `axis='device'`
     * intervals. Used to grant The First Bond laurel exactly once across the
     * lifetime of the listener. Null if no device-axis row exists.
     */
    @Query(
        "SELECT deviceKey FROM sanctum_events " +
            "WHERE axis = 'device' AND deviceKey IS NOT NULL " +
            "ORDER BY startTs ASC LIMIT 1"
    )
    suspend fun firstEverBoundDeviceKey(): String?

    /** Per-DAC audible-ms: sum of fidelity-interval durations attributed to a given DAC. */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'fidelity' AND deviceKey = :deviceKey"
    )
    suspend fun sumFidelityDurationForDeviceKey(deviceKey: String): Long

    /** Per-DAC BP audible-ms — numerator of the `bpPercentLine` derivation. */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'fidelity' AND value = 'BIT_PERFECT' AND deviceKey = :deviceKey"
    )
    suspend fun sumBitPerfectDurationForDeviceKey(deviceKey: String): Long

    /** Per-DAC fault count — survived-faults line on the DAC card. */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events " +
            "WHERE axis = 'fault' AND deviceKey = :deviceKey"
    )
    suspend fun countFaultsForDeviceKey(deviceKey: String): Long

    /** Per-DAC codec histogram — top-format line on the DAC card. */
    @Query(
        "SELECT value AS bucket, IFNULL(SUM(endTs - startTs), 0) AS totalMs FROM sanctum_events " +
            "WHERE axis = 'codec' AND deviceKey = :deviceKey GROUP BY value ORDER BY totalMs DESC"
    )
    suspend fun codecHistogramForDeviceKey(deviceKey: String): List<BucketDurationRow>


    /** twilight_watch — audible time between localHour 20..23 inclusive. */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'fidelity' AND localHour BETWEEN 20 AND 23"
    )
    suspend fun sumDurationTwilightHours(): Long

    /** full_cycle — peak single calendar-day audible-ms (start-day-attributed per SanctumWriter dayKey convention). */
    @Query(
        "SELECT IFNULL(MAX(dayTotal), 0) FROM (" +
            "SELECT SUM(endTs - startTs) AS dayTotal FROM sanctum_events " +
            "WHERE axis = 'fidelity' GROUP BY dayKey" +
            ")"
    )
    suspend fun peakSingleDayAudibleMs(): Long

    /** cantors_anchor — most whole-track plays of any single song. */
    @Query(
        "SELECT IFNULL(MAX(plays), 0) FROM (" +
            "SELECT COUNT(*) AS plays FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' AND songId IS NOT NULL " +
            "GROUP BY songId" +
            ")"
    )
    suspend fun peakSingleSongPlays(): Long


    /**
     * Returns just the `value` column for every row at [axis] — feeds the
     * stamper's diff path. Bounded row count even at maturity: 22
     * ladders × 12 ranks + 5 OneShots ≤ 269 max stamps lifetime under
     * `laurel_conferred`; per-DAC tiered service + one-shots under
     * `dac_laurel_conferred` is dominated by DAC count × ~12 lifetime
     * accolades each.
     */
    @Query("SELECT value FROM sanctum_events WHERE axis = :axis")
    suspend fun selectAllConferralKeysForAxis(axis: String): List<String>

    /**
     * Returns (value, startTs) pairs for every row at [axis] — feeds the
     * reducer-side date-population pass. Same bounded row count as
     * [selectAllConferralKeysForAxis].
     */
    @Query("SELECT value, startTs FROM sanctum_events WHERE axis = :axis")
    suspend fun selectAllConferralsForAxis(axis: String): List<KeyTimestampRow>

    // Rediscovery rollup queries: all read-only @Query additions. The Sanctum schema is
    // inviolate — no columns added, no tables dropped. These queries consume
    // the existing spine to populate the daily precompute rollups.



    /**
     * All-time whole-track count per song, unioning covenant (`axis='session' value='whole_track'`),
     * heretical (`axis='heretical_completion' value='whole_track'`), and Penitent
     * (`axis='penitent_completion'`) completion rows.
     *
     * Counts heretical and Penitent completions as well as covenant ones. Auguries are taste-prediction, fidelity-orthogonal — heretical and Penitent
     * listening predict taste the same way covenant listening does. Songs played across all pipelines
     * accumulate plays in the same GROUP BY songId bucket.
     *
     * **Penitent arm carries NO `value='whole_track'` predicate:**
     * `penitent_completion` rows carry grant-state (`strict|repack|resample|dsp|denied|native`), never
     * the literal `'whole_track'` — so a value-filter on the Penitent arm would match zero rows
     * and silently break the count.
     *
     * Drives WholeTrackCountAllTime rollup in [RediscoveryChunkMaterialize] and
     * [RediscoveryDailyPrecompute].
     */
    @Query(
        "SELECT songId, COUNT(*) as cnt FROM sanctum_events " +
            "WHERE (axis = 'session' AND value = 'whole_track' " +
            "    OR axis = 'heretical_completion' AND value = 'whole_track' " +
            "    OR axis = 'penitent_completion') " +
            "AND songId IS NOT NULL AND songId > :afterId " +
            "GROUP BY songId ORDER BY songId LIMIT :limit"
    )
    suspend fun wholeTrackCountsAllTimeUnionPage(afterId: Long, limit: Int): List<SongCountPair>

    /** Every per-song count, read as [wholeTrackCountsAllTimeUnionPage] pages in `songId` order ([drainKeyset]). Each page re-scans the qualifying rows after its cursor to group them, so a drain costs pages times that scan. */
    suspend fun wholeTrackCountsAllTimeUnion(): List<SongCountPair> =
        drainKeyset(NARROW_PAGE_SIZE, { it.songId }, ::wholeTrackCountsAllTimeUnionPage)

    /**
     * Count of wayward whole-track completions across BOTH wayward roads —
     * `heretical_completion value='whole_track'` plus ALL `penitent_completion`
     * rows. The penitent arm carries NO value predicate because
     * `penitent_completion.value` is a grant-state token (strict/repack/resample/
     * dsp/denied/native), never 'whole_track' — every penitent_completion is a natural-EOS
     * whole-track completion regardless of grant outcome (DENIED counts: the track
     * was heard whole; exclusive was merely refused). These are the two wayward arms
     * of [wholeTrackCountsAllTimeUnion]; the covenant arm is deliberately excluded so
     * the orthodox tally stays orthodox.
     */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events WHERE " +
            "(axis = 'heretical_completion' AND value = 'whole_track') " +
            "OR (axis = 'penitent_completion')"
    )
    suspend fun countWaywardWholeTracksAllTime(): Long

    /**
     * Whole-track count per song since [sinceTs], unioning covenant, heretical, and Penitent
     * completion rows.
     *
     * Counts heretical and Penitent completions as well as covenant ones. Same rationale
     * as [wholeTrackCountsAllTimeUnion] — auguries are taste-prediction and take no stance on
     * fidelity. Penitent arm carries NO `value='whole_track'` predicate
     * — see [wholeTrackCountsAllTimeUnion] KDoc for the structural reason.
     *
     * Drives TopGenres30d, RisingFavorites, LapseAnchorThreshold, AnchorAlbumDensity, and
     * RisingFavorites rollups in [RediscoveryChunkMaterialize] and
     * [RediscoveryDailyPrecompute].
     */
    @Query(
        "SELECT songId, COUNT(*) as cnt FROM sanctum_events " +
            "WHERE (axis = 'session' AND value = 'whole_track' " +
            "    OR axis = 'heretical_completion' AND value = 'whole_track' " +
            "    OR axis = 'penitent_completion') " +
            "AND songId IS NOT NULL AND songId > :afterId " +
            "AND startTs >= :sinceTs " +
            "GROUP BY songId ORDER BY songId LIMIT :limit"
    )
    suspend fun wholeTrackCountsSinceUnionPage(sinceTs: Long, afterId: Long, limit: Int): List<SongCountPair>

    /** Every per-song count since [sinceTs], read as [wholeTrackCountsSinceUnionPage] pages in `songId` order ([drainKeyset]). Each page re-scans the qualifying rows after its cursor to group them, so a drain costs pages times that scan. */
    suspend fun wholeTrackCountsSinceUnion(sinceTs: Long): List<SongCountPair> =
        drainKeyset(NARROW_PAGE_SIZE, { it.songId }) { afterId, limit -> wholeTrackCountsSinceUnionPage(sinceTs, afterId, limit) }


    /**
     * Last whole_track timestamp for a specific song — drives DaysSinceLastWholeTrack rollup.
     * Returns null if the song has never been played.
     */
    @Query(
        "SELECT MAX(startTs) FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' AND songId = :songId"
    )
    suspend fun lastWholeTrackTsForSong(songId: Long): Long?

    /**
     * (songId, startTs) pairs for whole_track events since [sinceTs], ordered for
     * RecencyReplayIndex construction. Ordered by songId then startTs for
     * efficient per-song grouping.
     */
    @Query(
        "SELECT id, songId, startTs FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' AND songId IS NOT NULL " +
            "AND startTs >= :sinceTs AND id > :afterId " +
            "ORDER BY id LIMIT :limit"
    )
    suspend fun wholeTrackTimestampsPage(sinceTs: Long, afterId: Long, limit: Int): List<SongTimestampPageRow>

    /**
     * Every whole-track `(songId, startTs)` since [sinceTs], ordered by `songId` then `startTs`.
     * Read as [wholeTrackTimestampsPage] pages in `id` order ([drainKeyset]), then sorted (the former
     * `ORDER BY songId, startTs`).
     */
    suspend fun wholeTrackTimestampsSince(sinceTs: Long): List<SongTimestampPair> =
        drainKeyset(NARROW_PAGE_SIZE, { it.id }) { afterId, limit -> wholeTrackTimestampsPage(sinceTs, afterId, limit) }
            .map { it.row }
            .sortedWith(compareBy({ it.songId }, { it.startTs }))

    /**
     * All session events for FateRollup computation.
     *
     * Returns session_start and whole_track rows ordered by startTs so the fate-event
     * walk-through can proceed in temporal order. Only session-axis rows with a songId are
     * included — these are the per-track events (session_start = track started, whole_track
     * = track completed).
     *
     * The scan looks back [sinceTs] to bound the computation to a reasonable window
     * (e.g. the last 180 days). Fate events outside the window are not counted.
     */
    @Query(
        "SELECT id, axis, value, songId, startTs, localHour FROM sanctum_events " +
            "WHERE axis = 'session' AND songId IS NOT NULL " +
            "AND startTs >= :sinceTs AND id > :afterId " +
            "ORDER BY id LIMIT :limit"
    )
    suspend fun sessionEventsForFateScanPage(sinceTs: Long, afterId: Long, limit: Int): List<FateScanPageRow>

    /**
     * Every session row since [sinceTs] for the fate scan, ordered by `startTs`. Read as
     * [sessionEventsForFateScanPage] pages in `id` order ([drainKeyset]), then sorted (stable, so equal
     * `startTs` keep `id` order; the former `ORDER BY startTs`).
     */
    suspend fun sessionEventsForFateScan(sinceTs: Long): List<FateScanRow> =
        drainKeyset(NARROW_PAGE_SIZE, { it.id }) { afterId, limit -> sessionEventsForFateScanPage(sinceTs, afterId, limit) }
            .map { it.row }
            .sortedBy { it.startTs }

    /**
     * (songId, localHour) pairs for whole_track events since [sinceTs] — drives
     * ChunkSignatures rollup construction. The chunk a play belongs to is
     * determined from localHour per the chunk boundaries.
     */
    @Query(
        "SELECT id, songId, localHour FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' AND songId IS NOT NULL " +
            "AND startTs >= :sinceTs AND id > :afterId " +
            "ORDER BY id LIMIT :limit"
    )
    suspend fun chunkSignatureSourcePage(sinceTs: Long, afterId: Long, limit: Int): List<SongHourPageRow>

    /** Every whole-track `(songId, localHour)` since [sinceTs], read as [chunkSignatureSourcePage] pages in `id` order ([drainKeyset]). */
    suspend fun chunkSignatureSourceSince(sinceTs: Long): List<SongHourPair> =
        drainKeyset(NARROW_PAGE_SIZE, { it.id }) { afterId, limit -> chunkSignatureSourcePage(sinceTs, afterId, limit) }
            .map { it.row }


    /**
     * Returns the count of `axis='augury_unlock'` rows in the event log.
     *
     * Used by [com.voxmachinaaudio.player.data.rediscovery.threshold.AuguryUnlockAnnouncer.maybeRunInstallFixup]
     * to detect whether a precise co-write row already exists before inserting an
     * approximate fixup row. The fixup is idempotent — if any augury_unlock row
     * exists (precise or approximate), no second row is written.
     */
    @Query("SELECT COUNT(*) FROM sanctum_events WHERE axis = 'augury_unlock'")
    suspend fun countAuguryUnlockRows(): Int


    /**
     * Reactive existence sentinel for the `axis='augury_unlock'` event row.
     *
     * Emits `true` as soon as at least one `augury_unlock` row exists in
     * `sanctum_events` — regardless of the row's `value` field. No `value`
     * filter is applied: both the precise co-write row (value = DAC slug, written
     * by [com.voxmachinaaudio.player.data.rediscovery.threshold.AuguryUnlockAnnouncer.checkAndAnnounce])
     * and the upgrade-cohort approximate fixup row (value = `'approximate'`,
     * written by [com.voxmachinaaudio.player.data.rediscovery.threshold.AuguryUnlockAnnouncer.maybeRunInstallFixup])
     * both satisfy the predicate. Remains `true` for the lifetime of the account —
     * the row is never deleted and travels in the Sanctum manual archive
     * (`.vox-annal`), so a restore onto a fresh install reopens the gate by
     * construction.
     *
     * This is the **carried-fact source** for the Codex "Auguries Vouchsafed"
     * (XXXV) gate — replacing the device-local
     * [com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryPreferenceStore.auguryUnlockAnnounced]
     * preference, which the archive was never built to carry. The preference
     * retains its narrow role as a one-time announcement-toast guard only.
     *
     * Sibling to [codexXxviiReadFlow] on the reactive EXISTS pattern.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM sanctum_events WHERE axis = 'augury_unlock')")
    fun auguryUnlockedFlow(): Flow<Boolean>


    /**
     * Reactive existence sentinel for the reliquarium trace-completion one-shot row.
     *
     * Emits `true` once the `axis='one_shot' value='reliquarium_traced'` row has been
     * written (tap-join gate success path). Remains `true` for the lifetime of the
     * account — the row is never deleted (append-only spine contract).
     *
     * **Archive carry:** because `sanctum_events` is
     * an archived/carried table (carried in the `.vox-annal` envelope at v24), this
     * sentinel survives a restore. The seventh chamber, once earned, does not re-lock
     * on a fresh install after restore — the unlock travels with the archive.
     *
     * **Convention-only coupling:** this query embeds `'one_shot'` and
     * `'reliquarium_traced'` as hardcoded SQL string literals. Room `@Query` cannot
     * reference Kotlin `const val` declarations. If either string changes,
     * [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.VALUE_RELIQUARIUM_TRACED]
     * and this `@Query` must be updated in lockstep — there is no compile-time check.
     *
     * Sibling to [codexXxviiReadFlow] on the reactive EXISTS pattern.
     */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM sanctum_events " +
            "WHERE axis = 'one_shot' AND value = 'reliquarium_traced')"
    )
    fun reliquariumUnlockedFlow(): Flow<Boolean>


    /**
     * Reactive read-sentinel for the XXVII viewport-dwell one-shot (the stored `codex_xxvii_read` value keeps its original name; the Sanctum is Entry XXXIV).
     *
     * Emits `true` once the `axis='one_shot' value='codex_xxvii_read'` row has been
     * written (3-second contiguous viewport dwell on XXXIV's unlocked body).
     * Remains `true` for the lifetime of the account — the row is never deleted.
     *
     * Flow variant so the [com.voxmachinaaudio.player.data.sanctum.HeretikaGates]
     * combiner recomposes the Frontispiece gate the moment the sentinel fires without
     * polling. Returns `false` for every listener until the sentinel is written.
     */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM sanctum_events " +
            "WHERE axis = 'one_shot' AND value = 'codex_xxvii_read')"
    )
    fun codexXxviiReadFlow(): Flow<Boolean>

    /**
     * One-shot existence predicate — returns `true` if at least one row with the given
     * `axis` and `value` already exists in `sanctum_events`.
     *
     * **Atomicity anchor:** this query is always called INSIDE a Room
     * `db.withTransaction { … }` block (see
     * [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.recordOneShotIfAbsent]).
     * SQLite's serialized write-lock makes the check-and-insert sequence TOCTOU-safe:
     * no second writer can insert between the EXISTS read and the conditional INSERT
     * while the transaction is open. Placing `@Transaction` here alone would NOT
     * achieve this — the annotation must wrap the two-call sequence in the caller
     *.
     *
     * Used exclusively by [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.recordOneShotIfAbsent];
     * do NOT call from any path that is not already inside a `withTransaction` block.
     */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM sanctum_events " +
            "WHERE axis = :axis AND value = :value)"
    )
    suspend fun existsForAxisValue(axis: String, value: String): Boolean

    /**
     * Count of natural heretical-completion events. Drives the [HeretikaGates] threshold
     * dial (25 / 50 / 100 / 200 / 400 / 800 completions).
     *
     * Emitted by [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.recordHereticalCompletion]
     * only on natural-EOS under the HERETICAL policy (not skip / error / cancel / policy-switch).
     * Flow variant so the dais recomposes on every new completion row without polling.
     */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events " +
            "WHERE axis = 'heretical_completion' AND value = 'whole_track'"
    )
    fun hereticalCompletionsCount(): Flow<Long>


    /**
     * Distinct audible dayKeys from covenant (`axis='fidelity'`), heretical
     * (`axis='heretical_listening'`), and Penitent (`axis='penitent_listening'`)
     * interval rows, ordered descending.
     *
     * Counts heretical and Penitent listening days as well as covenant fidelity days
     * in the day-streak computation. A listener whose only listening was on a wayward road
     * should still earn streak credit — the road walked is the truth regardless of which
     * pipeline carried it.
     */
    @Query(
        "SELECT DISTINCT dayKey FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening', 'penitent_listening') ORDER BY dayKey DESC"
    )
    suspend fun distinctAudibleDayKeysDescUnion(): List<String>

    /**
     * Total audible-ms across covenant fidelity rows, heretical listening rows, and
     * Penitent listening rows.
     *
     * Extends [sumAllFidelityDurationMs] to include heretical and Penitent listening. Used
     * for total hours and derived statistics where the listener's intent (heretical,
     * Penitent, or covenantal) is irrelevant to the count.
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening', 'penitent_listening')"
    )
    suspend fun sumAllAudibleDurationMsUnion(): Long

    /**
     * Dawn-watch audible-ms (localHour 4..7 inclusive) across covenant, heretical, and
     * Penitent interval rows.
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening', 'penitent_listening') AND localHour BETWEEN 4 AND 7"
    )
    suspend fun sumDurationDawnHoursUnion(): Long

    /**
     * Witching-hour audible-ms (localHour 0..3 inclusive) across covenant, heretical, and
     * Penitent interval rows.
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening', 'penitent_listening') AND localHour BETWEEN 0 AND 3"
    )
    suspend fun sumDurationWitchingHoursUnion(): Long

    /**
     * Twilight-watch audible-ms (localHour 20..23 inclusive) across covenant, heretical,
     * and Penitent interval rows.
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening', 'penitent_listening') AND localHour BETWEEN 20 AND 23"
    )
    suspend fun sumDurationTwilightHoursUnion(): Long

    /**
     * Total audible-ms for a single named axis — used to build the set-apart Fidelity
     * rows in the Witnessed Audible chapter.
     *
     * Callers: `SanctumViewModel.computeWitnessedAudibleState` — invoked with `'heretical_listening'` and
     * `'penitent_listening'` to populate the two set-apart Fidelity rows.
     *
     * Returns 0 if no rows exist for the given axis (IFNULL guard).
     */
    @Query("SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events WHERE axis = :axis")
    suspend fun sumDurationMsByAxis(axis: String): Long

    /**
     * Peak single calendar-day audible-ms across covenant, heretical, and Penitent
     * interval rows.
     *
     * The union sums all three axes per dayKey before taking the maximum, so a day that
     * has covenant AND heretical AND Penitent listening accumulates all toward that day's
     * total — correctly reflecting the true audible depth of that calendar day.
     */
    @Query(
        "SELECT IFNULL(MAX(dayTotal), 0) FROM (" +
            "SELECT SUM(endTs - startTs) AS dayTotal FROM sanctum_events " +
            "WHERE axis IN ('fidelity', 'heretical_listening', 'penitent_listening') GROUP BY dayKey" +
            ")"
    )
    suspend fun peakSingleDayAudibleMsUnion(): Long

    /**
     * Peak whole-track plays of any single song, unioning covenant (`axis='session'
     * value='whole_track'`), heretical (`axis='heretical_completion' value='whole_track'`),
     * and Penitent (`axis='penitent_completion'`) completion rows.
     *
     * Songs played across all pipelines accumulate plays in the same GROUP BY songId bucket,
     * correctly reflecting a listener's total obsessive-replay depth regardless of which
     * pipeline delivered it. `songId IS NOT NULL` filter mirrors the covenant query — only
     * plays attributable to a known library entry count. Penitent arm carries NO
     * `value='whole_track'` predicate — see [wholeTrackCountsAllTimeUnion] KDoc.
     */
    @Query(
        "SELECT IFNULL(MAX(plays), 0) FROM (" +
            "SELECT COUNT(*) AS plays FROM sanctum_events " +
            "WHERE (axis = 'session' AND value = 'whole_track' " +
            "    OR axis = 'heretical_completion' AND value = 'whole_track' " +
            "    OR axis = 'penitent_completion') " +
            "AND songId IS NOT NULL " +
            "GROUP BY songId" +
            ")"
    )
    suspend fun peakSingleSongPlaysUnion(): Long


    /**
     * Reverse-lookup: find the covenant-witnessed canonical deviceKey for a given productName.
     *
     * Reads the `device_name` axis (written by the covenant descriptor scanner) in reverse —
     * given the route's `AudioDeviceInfo.productName`, exact-match it against `device_name`
     * values to find the canonical `%04X:%04X` deviceKey. Returns null if covenant has never
     * witnessed the productName.
     *
     * **Rule:** the wayward `deviceKey` for USB DACs MUST come from this reverse-lookup.
     * Null when covenant has not witnessed the DAC preserves the dark-record posture.
     */
    @Query(
        "SELECT deviceKey FROM sanctum_events " +
            "WHERE axis = 'device_name' AND value = :productName AND deviceKey IS NOT NULL " +
            "ORDER BY startTs DESC LIMIT 1"
    )
    suspend fun selectCanonicalDeviceKeyByName(productName: String): String?


    /**
     * Total heretical listening duration (all device keys).
     * Drives the heretical hours ladder.
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'heretical_listening'"
    )
    suspend fun sumHereticalListeningMsAll(): Long

    /**
     * Total heretical whole-track completions (all device keys).
     * Drives the heretical tracks ladder.
     */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events " +
            "WHERE axis = 'heretical_completion' AND value = 'whole_track'"
    )
    suspend fun countHereticalWholeTracksAll(): Long


    /**
     * Total Penitent listening duration, all grant-states.
     * Drives the Penitent hours ladder (all grant-states).
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'penitent_listening'"
    )
    suspend fun sumPenitentListeningMsAll(): Long

    /**
     * Total Penitent listening duration filtered by grant-state value.
     * Drives the strict and denied Penitent ladders (`value='strict'` / `value='denied'`).
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'penitent_listening' AND value = :value"
    )
    suspend fun sumPenitentListeningMsByValue(value: String): Long

    /**
     * Total Penitent whole-track completions, all grant-states.
     * Drives the Penitent whole-tracks ladder.
     */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events " +
            "WHERE axis = 'penitent_completion'"
    )
    suspend fun countPenitentWholeTracksAll(): Long

    /**
     * Count of Penitent whole-track completions filtered by grant-state value.
     * Drives the denied-count one-shot (`value='denied'` against a 50-track threshold).
     */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events " +
            "WHERE axis = 'penitent_completion' AND value = :value"
    )
    suspend fun countPenitentWholeTracksByValue(value: String): Long

    /**
     * Distinct grant-state values ever observed on `penitent_listening` rows.
     * Drives Whole Confession (all six states, including native, witnessed).
     */
    @Query(
        "SELECT DISTINCT value FROM sanctum_events " +
            "WHERE axis = 'penitent_listening' AND value IS NOT NULL"
    )
    suspend fun distinctPenitentGrantStates(): List<String>


    /**
     * Timestamp of the earliest heretical session start row ever.
     * Drives First Step. Returns null if no heretical sessions exist.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'heretical_session_start'"
    )
    suspend fun firstHereticalSessionStartTs(): Long?

    /**
     * Timestamp of the earliest heretical whole-track completion ever.
     * Drives First Whole. Returns null if no heretical completions exist.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'heretical_completion' AND value = 'whole_track'"
    )
    suspend fun firstHereticalCompletionTs(): Long?

    /**
     * Timestamp of the earliest Penitent session start row ever.
     * Drives First Petition. Returns null if no Penitent sessions exist.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'penitent_session_start'"
    )
    suspend fun firstPenitentSessionStartTs(): Long?

    /**
     * Timestamp of the earliest Penitent grant (any non-denied value) — first `penitent_listening`
     * or `penitent_completion` row with `value IN ('strict','repack','resample','dsp','native')`.
     * Drives Answer Received and First Answered.
     * Returns null if no granted Penitent session exists.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'penitent_listening' AND value IN ('strict','repack','resample','dsp','native')"
    )
    suspend fun firstPenitentGrantTs(): Long?

    /**
     * Timestamp of the earliest Penitent strict-grant (`value='strict'`) listening row.
     * Drives Bits Unbent. Returns null if no strict-grant row exists.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'penitent_listening' AND value = 'strict'"
    )
    suspend fun firstPenitentStrictTs(): Long?

    /**
     * Timestamp of the earliest Penitent denied listening row (`value='denied'`).
     * Drives Grace in Refusal. Returns null if no denied row exists.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'penitent_listening' AND value = 'denied'"
    )
    suspend fun firstPenitentDeniedTs(): Long?

    /**
     * Timestamp of the earliest Penitent repack listening row (`value='repack'`).
     * Drives Measured Repack. Returns null if no repack row exists.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'penitent_listening' AND value = 'repack'"
    )
    suspend fun firstPenitentRepackTs(): Long?

    /**
     * Count of distinct non-null deviceKeys on `penitent_session_start` rows.
     * Drives Steadfast Supplicant (≥5 distinct deterministically-identified routes:
     * covenant-witnessed USB DACs (`VVVV:PPPP`) AND the static non-USB sentinels
     * (`"speaker"`/`"wired"`/`"bt:<name>"`). SQL NULL exclusion means only
     * un-witnessed USB DACs (null deviceKey) are ignored; speaker/wired/bt each count as
     * a distinct route the listener petitioned.
     */
    @Query(
        "SELECT COUNT(DISTINCT deviceKey) FROM sanctum_events " +
            "WHERE axis = 'penitent_session_start' AND deviceKey IS NOT NULL"
    )
    suspend fun countDistinctPenitentDeviceKeys(): Long

    /**
     * True (1) if a single non-null deviceKey has rows with BOTH a granted value
     * (`value IN ('strict','repack','resample','dsp','native')`) AND `value='denied'` on
     * `penitent_listening` rows. Drives Witnessed Shift.
     * Returns 1 if such a deviceKey exists, 0 otherwise.
     */
    @Query(
        "SELECT COUNT(*) > 0 FROM (" +
            "SELECT deviceKey FROM sanctum_events " +
            "WHERE axis = 'penitent_listening' AND value IN ('strict','repack','resample','dsp','native') AND deviceKey IS NOT NULL " +
            "INTERSECT " +
            "SELECT deviceKey FROM sanctum_events " +
            "WHERE axis = 'penitent_listening' AND value = 'denied' AND deviceKey IS NOT NULL" +
            ")"
    )
    suspend fun existsPenitentShiftDeviceKey(): Boolean


    /**
     * Total heretical listening duration for a given deviceKey.
     * Drives the per-route heretical hours ladder.
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'heretical_listening' AND deviceKey = :deviceKey AND deviceKey IS NOT NULL"
    )
    suspend fun sumHereticalListeningMsForDeviceKey(deviceKey: String): Long

    /**
     * Total heretical whole-track completions for a given deviceKey.
     * Drives the per-route heretical tracks ladder.
     */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events " +
            "WHERE axis = 'heretical_completion' AND value = 'whole_track' " +
            "AND deviceKey = :deviceKey AND deviceKey IS NOT NULL"
    )
    suspend fun countHereticalWholeTracksForDeviceKey(deviceKey: String): Long

    /**
     * Timestamp of the first heretical session start for a given deviceKey.
     * Drives First Heretical on this route. Returns null if none.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'heretical_session_start' AND deviceKey = :deviceKey AND deviceKey IS NOT NULL"
    )
    suspend fun firstHereticalSessionStartTsForDeviceKey(deviceKey: String): Long?


    /**
     * Total Penitent listening duration for a given deviceKey, all grant-states.
     * Drives the per-route Penitent hours ladder.
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'penitent_listening' AND deviceKey = :deviceKey AND deviceKey IS NOT NULL"
    )
    suspend fun sumPenitentListeningMsForDeviceKey(deviceKey: String): Long

    /**
     * Total Penitent listening duration for a given deviceKey and grant-state value.
     * Drives the per-route strict and denied ladders (`value='strict'` / `value='denied'`).
     */
    @Query(
        "SELECT IFNULL(SUM(endTs - startTs), 0) FROM sanctum_events " +
            "WHERE axis = 'penitent_listening' AND deviceKey = :deviceKey " +
            "AND deviceKey IS NOT NULL AND value = :value"
    )
    suspend fun sumPenitentListeningMsForDeviceKeyAndValue(deviceKey: String, value: String): Long

    /**
     * Total Penitent whole-track completions for a given deviceKey, all grant-states.
     * Drives the per-route Penitent whole-tracks ladder.
     */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events " +
            "WHERE axis = 'penitent_completion' AND deviceKey = :deviceKey AND deviceKey IS NOT NULL"
    )
    suspend fun countPenitentWholeTracksForDeviceKey(deviceKey: String): Long

    /**
     * Total Penitent whole-track completions for a given deviceKey and grant-state value.
     * Supports the per-route strict and constant-grant predicates.
     */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events " +
            "WHERE axis = 'penitent_completion' AND deviceKey = :deviceKey " +
            "AND deviceKey IS NOT NULL AND value = :value"
    )
    suspend fun countPenitentWholeTracksForDeviceKeyAndValue(deviceKey: String, value: String): Long

    /**
     * Timestamp of the first Penitent session start for a given deviceKey.
     * Drives Route Petitioned. Returns null if none.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'penitent_session_start' AND deviceKey = :deviceKey AND deviceKey IS NOT NULL"
    )
    suspend fun firstPenitentSessionStartTsForDeviceKey(deviceKey: String): Long?

    /**
     * Timestamp of the first Penitent grant (any non-denied value) for a given deviceKey.
     * Drives Route Granted. Returns null if none.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'penitent_listening' AND deviceKey = :deviceKey " +
            "AND deviceKey IS NOT NULL AND value IN ('strict','repack','resample','dsp','native')"
    )
    suspend fun firstPenitentGrantTsForDeviceKey(deviceKey: String): Long?

    /**
     * Timestamp of the first Penitent strict-grant (`value='strict'`) for a given deviceKey.
     * Drives Route Unbent. Returns null if none.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'penitent_listening' AND deviceKey = :deviceKey " +
            "AND deviceKey IS NOT NULL AND value = 'strict'"
    )
    suspend fun firstPenitentStrictTsForDeviceKey(deviceKey: String): Long?

    /**
     * Maximum consecutive Penitent sessions with a granted value (`value IN ('strict','repack',
     * 'resample','dsp','native')`) on a given deviceKey, ordered by startTs.
     *
     * **Approximation:** SQLite lacks window functions in Room queries; this returns a proxy
     * count — total granted rows for the deviceKey — which is always >= the actual streak.
     * The reducer in [SanctumViewModel.buildDacCard] must re-evaluate the real streak from
     * this data if precision is required. For the 10-consecutive gate, a total-granted count
     * of < 10 still correctly gates the one-shot; totals >= 10 call the streak reducer.
     *
     * Drives Constant Grant (≥10 consecutive granted sessions).
     */
    @Query(
        "SELECT COUNT(*) FROM sanctum_events " +
            "WHERE axis = 'penitent_listening' AND deviceKey = :deviceKey " +
            "AND deviceKey IS NOT NULL AND value IN ('strict','repack','resample','dsp','native')"
    )
    suspend fun countPenitentGrantedSessionsForDeviceKey(deviceKey: String): Long

    /**
     * All Penitent listening rows for a given deviceKey ordered by startTs, for streak evaluation.
     * Returns (value, startTs) pairs so the reducer can compute the actual consecutive-grant streak
     * needed for Constant Grant.
     */
    @Query(
        "SELECT id, value, startTs FROM sanctum_events " +
            "WHERE axis = 'penitent_listening' AND deviceKey = :deviceKey " +
            "AND id > :afterId ORDER BY id LIMIT :limit"
    )
    suspend fun penitentSessionsPage(deviceKey: String, afterId: Long, limit: Int): List<ValueTimestampPageRow>

    /**
     * Every `penitent_listening` row of [deviceKey], `startTs` ascending. Read as [penitentSessionsPage]
     * pages in `id` order ([drainKeyset]), then sorted (stable; the former `ORDER BY startTs ASC`).
     */
    suspend fun penitentSessionsForDeviceKey(deviceKey: String): List<ValueTimestampRow> =
        drainKeyset(NARROW_PAGE_SIZE, { it.id }) { afterId, limit -> penitentSessionsPage(deviceKey, afterId, limit) }
            .map { it.row }
            .sortedBy { it.startTs }


    /**
     * Earliest `startTs` across all rows in the event log (origin line).
     *
     * Returns null when `sanctum_events` is empty (no events recorded yet).
     * Used by [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel]
     * `computeMemoriaeSacraeState` as the empty-table gate: a null result
     * means the Memoriae Sacrae chamber has nothing to witness yet.
     */
    @Query("SELECT MIN(startTs) FROM sanctum_events")
    suspend fun earliestEventTs(): Long?

    /**
     * Earliest `axis='session' value='whole_track'` row — the first track ever
     * heard whole on the covenant path. Returns null if no such row exists.
     *
     * Used to derive the cornerstone relic (first work to find passage entire).
     */
    @Query(
        "SELECT startTs, songId FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' " +
            "ORDER BY startTs ASC LIMIT 1"
    )
    suspend fun firstWholeTrackRow(): TsSongRow?

    /**
     * Earliest whole-track session row with the BP_PURE_BIT set.
     *
     * The `1` literal corresponds to `BP_PURE_BIT` (= `1L`) declared in
     * [com.voxmachinaaudio.player.data.sanctum.SanctumLaurelReducers].
     * Room `@Query` cannot reference the Kotlin `const val` directly —
     * the value is inlined here with this comment as a compile-time
     * cross-reference. If `BP_PURE_BIT` ever changes from `1L`, this
     * query MUST be updated in lockstep.
     */
    @Query(
        "SELECT startTs, songId FROM sanctum_events " +
            "WHERE axis = 'session' AND value = 'whole_track' " +
            "AND (intValue & 1) = 1 " + // 1 = BP_PURE_BIT; Room @Query cannot reference the const
            "ORDER BY startTs ASC LIMIT 1"
    )
    suspend fun firstBitPerfectWholeTrackRow(): TsSongRow?

    /**
     * For each distinct codec token on `axis='codec'` rows, returns the codec
     * name and the timestamp of the very first time that codec was encountered.
     *
     * Results are returned in arbitrary order; the caller sorts by `firstTs`
     * ascending to produce the chronological lineage list.
     */
    @Query(
        "SELECT value AS codec, MIN(startTs) AS firstTs FROM sanctum_events " +
            "WHERE axis = 'codec' GROUP BY value"
    )
    suspend fun firstCrossingPerCodec(): List<CodecFirstRow>

    /**
     * Earliest timestamp of any DSD-domain render-route row
     * (`DSD_NATIVE` or `DSD_DOP`). Returns null if no DSD route has ever fired.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'render_route' AND value IN ('DSD_NATIVE', 'DSD_DOP')"
    )
    suspend fun firstDsdRouteTs(): Long?

    /**
     * Earliest timestamp of a `ui_gesture / integrity_open` row — first time
     * the listener opened the Sanctum. Returns null if never opened.
     */
    @Query(
        "SELECT MIN(startTs) FROM sanctum_events " +
            "WHERE axis = 'ui_gesture' AND value = 'integrity_open'"
    )
    suspend fun firstSanctumOpeningTs(): Long?

    /**
     * Earliest `axis='library_scan_total'` row whose count is non-empty — the first
     * time the catalog actually HELD works.
     *
     * **`intValue > 0` is load-bearing:** the very first
     * scan can record 0 (first launch, empty/unindexed library, media permission not
     * yet granted), and "the catalog was first counted on {date}: 0 works" is a false-
     * feeling, empty witness. The chamber wants the first MEANINGFUL count — the moment
     * the collection first existed — so the `> 0` filter is part of the contract, not an
     * optimisation. (`> 0` also excludes the schema-nullable null intValue.)
     *
     * NOTE: do NOT use [latestLibraryScanIntValueForAxis] for this — that returns only
     * the `intValue` from the most recent row.
     *
     * Returns null if no non-empty library scan row exists yet.
     */
    @Query(
        "SELECT startTs, intValue FROM sanctum_events " +
            "WHERE axis = 'library_scan_total' AND intValue > 0 ORDER BY startTs ASC LIMIT 1"
    )
    suspend fun firstCatalogScanRow(): TsIntRow?


    /**
     * **DEBUG-TEST-ONLY** — deletes the reliquarium trace-completion sentinel row.
     *
     * This is a deliberate, narrow exception to the `sanctum_events` append-only
     * contract. Its SOLE purpose is to re-arm the reliquarium join puzzle for
     * visual tuning in DEBUG builds after the chamber has been unlocked. It is
     * incapable of executing in a release build: the only production call path
     * is through [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.debugRearmReliquarium],
     * which is itself guarded at its call site by a `BuildConfig.DEBUG` composition
     * check in [com.voxmachinaaudio.player.ui.screens.sanctum.ChapterThresholdPage].
     * The method may exist as dead code in a compiled release artifact — it is never
     * reachable from any release execution path.
     *
     * **Convention-only coupling:** the SQL literals `'one_shot'` and
     * `'reliquarium_traced'` must stay in lockstep with
     * [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.VALUE_RELIQUARIUM_TRACED]
     * and the `@Query` in [reliquariumUnlockedFlow]. Room `@Query` cannot reference
     * Kotlin `const val` — if either string is renamed, all three sites must be
     * updated manually.
     */
    @Query("DELETE FROM sanctum_events WHERE axis = 'one_shot' AND value = 'reliquarium_traced'")
    suspend fun debugDeleteReliquariumSentinel()


    /**
     * Identify rows scheduled for deletion
     * by [deduplicateOverlappingAxisRows]. Read-only sibling; the SAME
     * predicate as the DELETE below so the forensic log lists exactly the
     * ids the destructive op will destroy.
     *
     * Returns the `id`s of rows that share `(axis, startTs)` with at least
     * one OTHER row whose `endTs` is smaller (or whose `endTs` ties but
     * `id` is smaller). The writer's invariant is one open interval per
     * axis at any moment; any two rows sharing `(axis, startTs)` are the
     * duplicate-pair signature of the earlier `advanceAxis` race.
     */
    @Query(
        "SELECT id FROM sanctum_events e1 " +
            "WHERE EXISTS (" +
            "  SELECT 1 FROM sanctum_events e2 " +
            "  WHERE e2.axis = e1.axis " +
            "    AND e2.startTs = e1.startTs " +
            "    AND (e2.endTs < e1.endTs " +
            "         OR (e2.endTs = e1.endTs AND e2.id < e1.id))" +
            ")"
    )
    suspend fun findOverlappingAxisRowVictims(): List<Long>

    /**
     * One-shot destructive dedup. For
     * every `(axis, startTs)` group with more than one row, keep the row
     * with the SMALLEST `endTs` (the canonical close emitted by
     * [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.WriterState.closeAllOpenAxisIntervals]
     * at the boundary's true close time; the racing duplicate had its
     * `nowMs()` captured slightly later). Ties on `endTs` are broken by
     * smaller `id`.
     *
     * Idempotent: re-running on a clean DB is a no-op. Predicate MUST
     * match [findOverlappingAxisRowVictims] verbatim so the forensic log
     * and the delete agree on the row set destroyed.
     */
    @Transaction
    @Query(
        "DELETE FROM sanctum_events " +
            "WHERE id IN (" +
            "  SELECT id FROM sanctum_events e1 " +
            "  WHERE EXISTS (" +
            "    SELECT 1 FROM sanctum_events e2 " +
            "    WHERE e2.axis = e1.axis " +
            "      AND e2.startTs = e1.startTs " +
            "      AND (e2.endTs < e1.endTs " +
            "           OR (e2.endTs = e1.endTs AND e2.id < e1.id))" +
            "  )" +
            ")"
    )
    suspend fun deduplicateOverlappingAxisRows()


    /**
     * **TEST-ONLY** — returns the forward-denormalized display stamp
     * (`albumDisplayName` / `albumDisplayArtist`) carried on the `session_start`
     * row for a given [songId], most-recent first.
     *
     * The `session_start` row is written UNCONDITIONALLY at
     * [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.onTrackTransition]
     * from the SAME stamp expression that seeds the later `whole_track` row
     * (`albumDisplayArtist = albumArtist ?? artist`). This query exposes that
     * stamp directly so a writer-side guard can assert on it without driving the
     * race-prone audible-frames whole_track qualification gate. The `topAlbums`
     * `MAX(albumDisplayArtist)` grouping consumer is covered separately by
     * [SanctumEventDaoTest].
     */
    @VisibleForTesting
    @Query(
        "SELECT albumDisplayName AS displayName, albumDisplayArtist AS displayArtist " +
            "FROM sanctum_events " +
            "WHERE axis = 'session_start' AND songId = :songId " +
            "ORDER BY startTs DESC"
    )
    suspend fun sessionStartDisplayStampForSong(songId: Long): List<SessionStartDisplayRow>
}


/**
 * (songId, whole-track count) projection for Rediscovery Augury rollup queries.
 */
data class SongCountPair(
    val songId: Long,
    val cnt: Int,
)

/**
 * (songId, startTs) projection for RecencyReplayIndex construction.
 */
data class SongTimestampPair(
    val songId: Long,
    val startTs: Long,
)

/**
 * Session-event row for FateRollup spine scan.
 */
data class FateScanRow(
    val axis: String,
    val value: String,
    val songId: Long?,
    val startTs: Long,
    val localHour: Int,
)

/**
 * (songId, localHour) projection for ChunkSignatures rollup construction.
 */
data class SongHourPair(
    val songId: Long,
    val localHour: Int,
)

/** Projection for [SanctumEventDao.selectAllSessions] / [SanctumEventDao.selectRecentSessions]. */
data class SessionRow(
    val startTs: Long,
    val endTs: Long,
    val intValue: Long?,
)

/** Projection for [SanctumEventDao.selectAllFidelityRows]. Drives the vigil reducer. */
data class FidelityRow(
    val startTs: Long,
    val endTs: Long,
    val value: String,
)

/** [SessionRow] with its `sanctum_events.id`, the keyset of [SanctumEventDao.selectSessionsPage]. */
data class SessionPageRow(
    val id: Long,
    @androidx.room.Embedded val row: SessionRow,
)

/** [SongTimestampPair] with its `sanctum_events.id`, the keyset of [SanctumEventDao.wholeTrackTimestampsPage]. */
data class SongTimestampPageRow(
    val id: Long,
    @androidx.room.Embedded val row: SongTimestampPair,
)

/** [FateScanRow] with its `sanctum_events.id`, the keyset of [SanctumEventDao.sessionEventsForFateScanPage]. */
data class FateScanPageRow(
    val id: Long,
    @androidx.room.Embedded val row: FateScanRow,
)

/** [SongHourPair] with its `sanctum_events.id`, the keyset of [SanctumEventDao.chunkSignatureSourcePage]. */
data class SongHourPageRow(
    val id: Long,
    @androidx.room.Embedded val row: SongHourPair,
)

/** [ValueTimestampRow] with its `sanctum_events.id`, the keyset of [SanctumEventDao.penitentSessionsPage]. */
data class ValueTimestampPageRow(
    val id: Long,
    @androidx.room.Embedded val row: ValueTimestampRow,
)

/** [FidelityRow] with its `sanctum_events.id`, the keyset of [SanctumEventDao.selectFidelityPage]. */
data class FidelityPageRow(
    val id: Long,
    @androidx.room.Embedded val row: FidelityRow,
)

/** Projection for top-N refrain queries keyed by Long id. */
data class IdCountRow(
    val id: Long,
    val plays: Int,
)

/**
 * Projection for the top-N album Refrain.
 *
 * Carries the grouped `albumId` + play count PLUS the forward-denormalized display
 * strings ([displayName] / [displayArtist]) surfaced via `MAX(...)` in
 * [SanctumEventDao.topAlbums]. Both display fields are null when every row in the
 * group predates the display stamp — the cohort that
 * `computeRefrainState` resolves via live-join fallback, then null-drops.
 */
data class AlbumRefrainRow(
    val id: Long,
    val plays: Int,
    val displayName: String?,
    val displayArtist: String?,
)

/**
 * Projection for [SanctumEventDao.allSongFingerprintGroups] — one row per DISTINCT
 * stamped `songFingerprint`, with its whole-track play count.
 */
data class SongFingerprintCountRow(
    val fingerprint: String,
    val plays: Int,
)

/**
 * Projection for [SanctumEventDao.songFingerprintRecencyCandidates] — one row per
 * `(fingerprint, songId)` candidate pair reachable from a matching `logical_song`'s
 * current membership. [matchCount] is the count of DISTINCT `logical_song` rows
 * matching [fingerprint] (constant across all rows sharing a fingerprint); [recencyTs]
 * is the most recent `startTs` among Sanctum rows carrying both [fingerprint] and
 * [songId].
 */
data class SongFingerprintCandidateRow(
    val fingerprint: String,
    val songId: Long,
    val matchCount: Int,
    val recencyTs: Long,
)

/**
 * **TEST-ONLY** projection for [SanctumEventDao.sessionStartDisplayStampForSong] —
 * the raw display-stamp fields carried on a `session_start` row.
 */
data class SessionStartDisplayRow(
    val displayName: String?,
    val displayArtist: String?,
)

/** Projection for top-N artist refrain (artistId is a normalized String). */
data class StringCountRow(
    val id: String,
    val plays: Int,
)

/** Projection for histogram bucket aggregates (codec, fidelity). */
data class BucketDurationRow(
    val bucket: String,
    val totalMs: Long,
)

/**
 * Projection for reducer-side date population —
 * (conferral key, first-stamp timestamp) pairs scoped to a given axis.
 */
data class KeyTimestampRow(
    val value: String,
    val startTs: Long,
)

/**
 * (startTs, songId) projection for first-witness queries in the Memoriae Sacrae
 * chamber. Used by [SanctumEventDao.firstWholeTrackRow] and
 * [SanctumEventDao.firstBitPerfectWholeTrackRow].
 */
data class TsSongRow(
    val startTs: Long,
    val songId: Long?,
)

/**
 * (codec, firstTs) projection for [SanctumEventDao.firstCrossingPerCodec].
 * One row per distinct codec token; `firstTs` is the MIN(startTs) for that codec.
 */
data class CodecFirstRow(
    val codec: String,
    val firstTs: Long,
)

/**
 * (startTs, intValue) projection for [SanctumEventDao.firstCatalogScanRow].
 * Carries the timestamp of the earliest library-scan-total row plus its count.
 */
data class TsIntRow(
    val startTs: Long,
    val intValue: Long?,
)

/**
 * (grant-state value, startTs) projection for Penitent per-route session ordering.
 * Used by [SanctumEventDao.penitentSessionsForDeviceKey] to compute the
 * consecutive-grant streak needed for Constant Grant (≥10 consecutive).
 */
data class ValueTimestampRow(
    val value: String,
    val startTs: Long,
)
