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
import androidx.room.Update
import com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver
import kotlinx.coroutines.flow.Flow

/**
 * DAO for [NetworkTrackWitnessEntity]. Dormant in production — no live
 * playback/queue-rehydration call site consults this DAO yet; the browse-time
 * stamp sites ([com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s/
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource]'s
 * own `toNetworkTrack` mapping functions) are its live writers,
 * reachable only once a caller threads a non-null DAO instance into those
 * classes' nullable `witnessDao` constructor parameter (dormant by
 * default, mirrors `browseSession`).
 */
@Dao
interface NetworkTrackWitnessDao {

    /**
     * Insert-or-update a witness row, keyed `(serverId, nativeId)` — same
     * read-then-write `@Transaction` idiom as
     * [TlsPinDao.recordOrConfirmPin]/[ServerEndpointDossierDao.recordWitness]
     * (see [NetworkTrackWitnessEntity]'s own "Uniqueness" KDoc paragraph for
     * why this project never uses the single-statement composite-conflict
     * upsert form).
     *
     * First call for a `(serverId, nativeId)` pair: creates the row from the
     * fresh evidence as-is.
     *
     * **Evidence never degrades on absence.** Subsequent
     * calls (a re-browse of the same track) do NOT blindly overwrite — this
     * method reads the existing row first and, per evidence column ([mbid],
     * [NetworkTrackWitnessEntity.artist]/[NetworkTrackWitnessEntity.album]/
     * [NetworkTrackWitnessEntity.title]/[NetworkTrackWitnessEntity.trackNumber]/
     * [NetworkTrackWitnessEntity.durationSec]/[NetworkTrackWitnessEntity.locatorPath]/
     * [NetworkTrackWitnessEntity.locatorBasename]), a fresh NON-NULL value
     * WINS (a genuine retag or re-observation overwrites) while a fresh NULL
     * falls back to whatever the existing row already held (absence of a
     * field on a transient thin re-browse — e.g. a server response that
     * momentarily omits `Album`/`RunTimeTicks`/mbid — is not counter-evidence
     * and must never demote a row). [WitnessTier] is then recomputed from
     * this MERGED evidence via the single pure source of tier logic,
     * [NetworkTrackWitnessResolver.tierFor] — never duplicated here or by a
     * caller. Because the merge law never loses a field the row already
     * held, the recomputed tier can only stay the same or improve; it can
     * never demote a previously-witnessed higher tier, no
     * [NetworkTrackWitnessResolver.healedTier] call needed at this stamp-time
     * grain (that combinator is reserved for the resolver-driven
     * cross-row healing — see below).
     *
     * [NetworkTrackWitnessEntity.orphanedSinceMs] is cleared to null and
     * [NetworkTrackWitnessEntity.ghost] cleared to false on every call (this
     * row was just observed live — the live-row-clears-the-clock
     * discipline, mirrors [EnrichmentDao.clearOrphanedSinceForLiveRows]), and
     * [NetworkTrackWitnessEntity.lastWitnessedAtMs] is bumped to [atMs] on
     * every call that reaches a write; see the "Idempotent-write elision"
     * note below for when a byte-identical no-op call is elided entirely and
     * the bump is skipped.
     *
     * **This is the STAMP primitive, not the resolver's mutual-healing
     * write.** The resolver-driven healing (a match found under a
     * DIFFERENT `nativeId` than the one currently on file, via
     * [NetworkTrackWitnessResolver.healedTier]) is a distinct write path, not
     * performed by this DAO.
     *
     * **Idempotent-write elision.**
     * Because [decideWitnessWrite] is the one stamp rule shared by this method and by
     * [upsertWitnesses] (which every browse-time stamp site reaches via
     * [com.voxmachinaaudio.player.network.library.stampNetworkTracks]),
     * eliding a byte-identical no-op write THERE cures all three lanes at once
     * without touching [NetworkTrackWitnessResolver]'s distinct healing path.
     * After the merge above, if the existing row is non-null AND already
     * `ghost = false` AND already `orphanedSinceMs = null` AND every merged
     * evidence column ([lane]/artist/album/title/trackNumber/durationSec/mbid/
     * locatorPath/locatorBasename/[WitnessTier]) is unchanged from that row,
     * the write is skipped entirely — [NetworkTrackWitnessEntity.lastWitnessedAtMs]
     * is NOT bumped. This is deliberate: a table-level `UPDATE`/`INSERT` on
     * this row would otherwise fire Room's `InvalidationTracker` and re-emit
     * [observeGhostCounts] downstream to [com.voxmachinaaudio.player.network.library.NetworkSourceCoordinator]'s
     * `serverRows` aggregation even though nothing about the row's observable
     * state changed — the root cause of the `getAlbum.view` runaway-loop
     * defect.
     * **The elision NEVER fires when the row needs un-ghosting or its grace
     * clock cleared** — `ghost = true` or `orphanedSinceMs != null` always
     * falls through to the write below, preserving the live-row-clears-
     * the-clock contract exactly (a genuinely stale/ghosted row's live
     * re-observation must still clear its state, even with byte-identical
     * evidence).
     */
    @Transaction
    suspend fun upsertWitness(
        serverId: String,
        lane: ServerLane,
        nativeId: String,
        artist: String?,
        album: String?,
        title: String?,
        trackNumber: Int?,
        durationSec: Int?,
        mbid: String?,
        locatorPath: String?,
        locatorBasename: String?,
        atMs: Long,
    ) {
        val evidence = NetworkTrackWitnessEvidence(
            nativeId = nativeId,
            artist = artist,
            album = album,
            title = title,
            trackNumber = trackNumber,
            durationSec = durationSec,
            mbid = mbid,
            locatorPath = locatorPath,
            locatorBasename = locatorBasename,
        )
        when (val write = decideWitnessWrite(byServerAndNativeId(serverId, nativeId), serverId, lane, evidence, atMs)) {
            WitnessWrite.Skip -> Unit
            is WitnessWrite.Insert -> insertIfAbsent(write.entity)
            is WitnessWrite.Update -> {
                // Every field comes from the merged entity, never from this function's raw parameters.
                val merged = write.entity
                touchExisting(
                    serverId = merged.serverId,
                    nativeId = merged.nativeId,
                    lane = merged.lane,
                    artist = merged.artist,
                    album = merged.album,
                    title = merged.title,
                    trackNumber = merged.trackNumber,
                    durationSec = merged.durationSec,
                    mbid = merged.mbid,
                    locatorPath = merged.locatorPath,
                    locatorBasename = merged.locatorBasename,
                    witnessTier = merged.witnessTier,
                    atMs = merged.lastWitnessedAtMs,
                )
            }
        }
    }

    /**
     * Stamps a page of tracks in ONE transaction at a constant number of statements: the page's
     * existing rows are read with one query, each stamp is decided in memory by the same
     * [decideWitnessWrite] rule [upsertWitness] applies (merge, tier recomputation, idempotent-write
     * elision, live-clears-the-clock), and the resulting inserts and updates are written as two
     * list statements. The outcome equals one [upsertWitness] call per stamp, in order: a nativeId
     * repeated within the page is decided against the row its earlier stamp left, and a stamp that
     * leaves its row byte-identical writes nothing. Keep [stamps] to [WITNESS_STAMP_CHUNK] rows or
     * fewer so the id list stays inside SQLite's bound-variable limit.
     */
    @Transaction
    suspend fun upsertWitnesses(
        serverId: String,
        lane: ServerLane,
        stamps: List<NetworkTrackWitnessEvidence>,
        atMs: Long,
    ) {
        if (stamps.isEmpty()) return
        val current = HashMap<String, NetworkTrackWitnessEntity>()
        byServerAndNativeIds(serverId, stamps.map { it.nativeId }.distinct()).forEach { current[it.nativeId] = it }
        val inserts = LinkedHashMap<String, NetworkTrackWitnessEntity>()
        val updates = LinkedHashMap<String, NetworkTrackWitnessEntity>()
        for (stamp in stamps) {
            when (val write = decideWitnessWrite(current[stamp.nativeId], serverId, lane, stamp, atMs)) {
                WitnessWrite.Skip -> Unit
                is WitnessWrite.Insert -> {
                    inserts[stamp.nativeId] = write.entity
                    current[stamp.nativeId] = write.entity
                }
                is WitnessWrite.Update -> {
                    // A row this page inserted has no rowId yet; its later stamp refines the insert.
                    if (stamp.nativeId in inserts) inserts[stamp.nativeId] = write.entity else updates[stamp.nativeId] = write.entity
                    current[stamp.nativeId] = write.entity
                }
            }
        }
        if (updates.isNotEmpty()) updateAll(updates.values.toList())
        if (inserts.isNotEmpty()) insertAll(inserts.values.toList())
    }

    /** [upsertWitnesses]'s read: the rows of [serverId] whose nativeId is in [nativeIds]. */
    @Query("SELECT * FROM network_track_witness WHERE serverId = :serverId AND nativeId IN (:nativeIds)")
    suspend fun byServerAndNativeIds(serverId: String, nativeIds: List<String>): List<NetworkTrackWitnessEntity>

    /** [upsertWitnesses]'s insert half: first-witness rows. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(entities: List<NetworkTrackWitnessEntity>)

    /** [upsertWitnesses]'s update half: whole rows, by their `rowId`. */
    @Update
    suspend fun updateAll(entities: List<NetworkTrackWitnessEntity>)

    /** [upsertWitness]'s update half of its per-row write (the insert half is
     *  the [OnConflictStrategy.IGNORE] insert). Returns the number of rows
     *  updated (0 or 1); [upsertWitness] does not use the count, since
     *  [decideWitnessWrite] has already chosen update or insert from the row it
     *  read. Not a public entry point on its own — same discipline as
     *  [TlsPinDao.touchExisting]. */
    @Query(
        "UPDATE network_track_witness SET lane = :lane, artist = :artist, album = :album, " +
            "title = :title, trackNumber = :trackNumber, durationSec = :durationSec, mbid = :mbid, " +
            "locatorPath = :locatorPath, locatorBasename = :locatorBasename, witnessTier = :witnessTier, " +
            "orphanedSinceMs = NULL, ghost = 0, lastWitnessedAtMs = :atMs " +
            "WHERE serverId = :serverId AND nativeId = :nativeId"
    )
    suspend fun touchExisting(
        serverId: String,
        nativeId: String,
        lane: ServerLane,
        artist: String?,
        album: String?,
        title: String?,
        trackNumber: Int?,
        durationSec: Int?,
        mbid: String?,
        locatorPath: String?,
        locatorBasename: String?,
        witnessTier: WitnessTier,
        atMs: Long,
    ): Int

    /** [upsertWitness]'s insert half — first-witness row creation. `IGNORE`
     *  on conflict is defensive belt-and-suspenders only — under
     *  [upsertWitness]'s own `@Transaction`, [decideWitnessWrite] having found
     *  no row already proves none exists to collide with. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: NetworkTrackWitnessEntity)

    /** Cascade tier-1 candidate lookup — every row for this server sharing
     *  [mbid]. Consumed by
     *  [com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver]'s
     *  caller. */
    @Query("SELECT * FROM network_track_witness WHERE serverId = :serverId AND mbid = :mbid")
    suspend fun candidatesByMbid(serverId: String, mbid: String): List<NetworkTrackWitnessEntity>

    /** Cascade tier-2 candidate lookup — every row for this server sharing
     *  the full shadow tuple. `IS`, not `=`, for every nullable column —
     *  SQLite's `=` operator is NEVER true when either operand is NULL
     *  (`NULL = NULL` evaluates to NULL/false), which would silently fail to
     *  match two rows that both genuinely carry a null `album`/`trackNumber`/
     *  `durationSec`; `IS` is SQLite's NULL-safe equality operator and
     *  matches Kotlin's own `==` semantics for this comparison. */
    @Query(
        "SELECT * FROM network_track_witness WHERE serverId = :serverId " +
            "AND artist IS :artist AND album IS :album AND title IS :title " +
            "AND trackNumber IS :trackNumber AND durationSec IS :durationSec"
    )
    suspend fun candidatesByShadowTuple(
        serverId: String,
        artist: String?,
        album: String?,
        title: String?,
        trackNumber: Int?,
        durationSec: Int?,
    ): List<NetworkTrackWitnessEntity>

    /** Session-cache-key lookup — the ONLY query this DAO exposes that reads
     *  by [NetworkTrackWitnessEntity.nativeId] (never used as a
     *  cross-session identity claim by any caller, only as "what did THIS
     *  session's server hand back for this row, last time"). */
    @Query("SELECT * FROM network_track_witness WHERE serverId = :serverId AND nativeId = :nativeId")
    suspend fun byServerAndNativeId(serverId: String, nativeId: String): NetworkTrackWitnessEntity?

    /**
     * The ONLY deletion primitive on this DAO — explicit,
     * user-initiated removal. No age/orphan/absence-driven delete query
     * exists by construction (mirrors [ServerEnrollmentEntity]'s own class
     * KDoc "Lifetime contract — user-managed only" discipline, ported to
     * this table's own no-destructive-prune law). Currently has no
     * caller; a future explicit "forget this track's
     * identity" affordance (not built) would be the first live caller.
     */
    @Query("DELETE FROM network_track_witness WHERE rowId = :rowId")
    suspend fun deleteExplicit(rowId: Long)


    /** Single-row lookup by the resolver's own `rowId` identity — the read
     *  half of a cross-row resolver [com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver.MatchResult.Matched],
     *  used by a healing caller to recover the CURRENT `nativeId` a matched
     *  row carries (scrobble-history correlation healing). */
    @Query("SELECT * FROM network_track_witness WHERE rowId = :rowId")
    suspend fun byRowId(rowId: Long): NetworkTrackWitnessEntity?

    /** Every witnessed row for one server — the sweep's own read source, drained from
     *  [allForServerPage] ([drainKeyset], [SONGS_PAGE_SIZE] rows a page; the drain contract in
     *  `KeysetDrain.kt` applies: a `reKeyServer` from another coroutine mid-drain can make one pass
     *  miss or repeat rows, which the sweep tolerates: a miss is repaired only at a later sweep). No `ghost` filter — the sweep itself decides
     *  which rows are eligible for grace-clock advancement. */
    suspend fun allForServer(serverId: String): List<NetworkTrackWitnessEntity> =
        drainKeyset(SONGS_PAGE_SIZE, { it.rowId }) { afterId, limit -> allForServerPage(serverId, afterId, limit) }

    /**
     * One bounded page of [allForServer]: the server's rows with `rowId` after [afterId], in `rowId` order.
     *
     * Figure: 16 columns (256 B of cell headers) plus about 0.5 KB of text at the stated average widths
     * (identity texts, locator path and basename, mbid), about 0.8 KB a row, [SONGS_PAGE_SIZE] rows is
     * about 0.16 MB. A server's row count scales with its library, so the read is paged.
     */
    @Query("SELECT * FROM network_track_witness WHERE serverId = :serverId AND rowId > :afterId ORDER BY rowId LIMIT :limit")
    suspend fun allForServerPage(serverId: String, afterId: Long, limit: Int): List<NetworkTrackWitnessEntity>

    /**
     * Sweep grace clock — mirrors [EnrichmentDao.setOrphanedSince]'s own
     * "no-op if already set" guard: the `WHERE orphanedSinceMs
     * IS NULL` clause preserves the ORIGINAL onset across repeated sweep
     * passes rather than restarting the grace window on every re-run.
     */
    @Query("UPDATE network_track_witness SET orphanedSinceMs = :atMs WHERE rowId = :rowId AND orphanedSinceMs IS NULL")
    suspend fun setOrphanedSinceIfUnset(rowId: Long, atMs: Long)

    /**
     * Ghost discriminant writer — the ONLY writer of
     * [NetworkTrackWitnessEntity.ghost] `true`. Never paired with a delete;
     * a ghosted row remains queryable (and its [ghostCountForServer] count
     * surfaces it) until an explicit [deleteExplicit] user action.
     *
     * **Optimistic-concurrency guard (mirrors
     * [setOrphanedSinceIfUnset]'s own no-op-on-precondition-mismatch shape).**
     * The `WHERE ... AND orphanedSinceMs = :expectedOrphanedSinceMs` clause
     * closes a TOCTOU window: the sweep reads a row's [NetworkTrackWitnessEntity.orphanedSinceMs]
     * to decide "aged past grace, ghost it," but a concurrent LIVE browse-time
     * [upsertWitness] can re-observe the same track and clear that column back
     * to `null` (the "live row clears the clock" rule) in the window
     * between the sweep's read and this write. An unconditional `UPDATE` would
     * still fire in that window, leaving a row the browse just PROVED live
     * marked `ghost = true` with `orphanedSinceMs` now `null` — a permanently
     * wrong, never-self-correcting state (no caller re-clears `ghost` once
     * set; [deleteExplicit] is the only way out). Passing the caller's OWN
     * just-read `orphanedSinceMs` as the precondition means: if the clock
     * changed (cleared, or re-stamped to a newer onset by a fresh miss)
     * between read and write, this `UPDATE` matches zero rows and silently
     * no-ops — the row's own fresh state (proven live, or now on a NEWER
     * grace clock) is authoritative, never overwritten by a stale decision.
     */
    @Query("UPDATE network_track_witness SET ghost = 1 WHERE rowId = :rowId AND orphanedSinceMs = :expectedOrphanedSinceMs")
    suspend fun setGhost(rowId: Long, expectedOrphanedSinceMs: Long)

    /** One row per server carrying at least one ghosted track — the
     *  coordinator's `ghostCount` surface. Servers with zero
     *  ghosts are simply absent (never a zero-count row) — callers default
     *  a missing key to 0. */
    @Query("SELECT serverId, COUNT(*) AS count FROM network_track_witness WHERE ghost = 1 GROUP BY serverId")
    fun observeGhostCounts(): Flow<List<ServerGhostCount>>

    /**
     * Reattachment re-key — the SOLE writer of an existing
     * row's `serverId` column. Called ONLY from
     * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
     * corroborated-reattachment transaction (with
     * [com.voxmachinaaudio.player.data.db.AbandonedServerIdentityDao.deleteByServerId]
     * in the SAME `db.withTransaction { }` block) — never called standalone,
     * since a re-key without the paired dead-letter delete would leave a
     * dangling dead-letter row pointing at a `serverId` no witness row is
     * keyed under anymore. `(serverId, nativeId)`'s own UNIQUE index is
     * preserved by construction: the OLD `serverId`'s rows are re-keyed to a
     * FRESH `serverId` that owns zero pre-existing witness rows (a brand-new
     * enrollment, by the reattachment trigger's own precondition), so no collision is
     * possible.
     *
     * **UNIQUE-collision assumption (defensive note).**
     * The "zero pre-existing rows" precondition above holds ONLY because
     * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
     * reattachment is single-flight per enroll call (one fresh `serverId`,
     * minted once, reattached at most once, immediately after its own
     * `persistAndWire`). If that precondition were ever violated — two
     * concurrent enrolls somehow reattaching the SAME abandoned `oldServerId`
     * onto two DIFFERENT `newServerId`s, or a caller invoking this method
     * standalone against a `newServerId` that already owns a colliding
     * `(serverId, nativeId)` row — this `UPDATE` would throw
     * `android.database.sqlite.SQLiteConstraintException` (the `(serverId,
     * nativeId)` UNIQUE index rejecting the collision), not silently merge or
     * overwrite. Fail-loud is the correct failure mode for that
     * structurally-unreachable case; no caller currently exercises it.
     *
     * @return the number of rows re-keyed — 0 is a legitimate, non-error
     *   outcome (the abandoned `serverId` already owned zero witness rows, or
     *   a double-enroll race's LOSER reached this call after the winner
     *   already re-keyed them away). Callers may log a diagnostic on 0 without
     *   treating it as a failure.
     */
    @Query("UPDATE network_track_witness SET serverId = :newServerId WHERE serverId = :oldServerId")
    suspend fun reKeyServer(oldServerId: String, newServerId: String): Int
}

/** [NetworkTrackWitnessDao.observeGhostCounts] row shape — Room-projected,
 *  not a full [NetworkTrackWitnessEntity]. */
data class ServerGhostCount(val serverId: String, val count: Int)

/** The most stamps one [NetworkTrackWitnessDao.upsertWitnesses] call takes (one transaction). */
const val WITNESS_STAMP_CHUNK: Int = 500

/** One track's observed evidence, as handed to [NetworkTrackWitnessDao.upsertWitnesses]. */
data class NetworkTrackWitnessEvidence(
    val nativeId: String,
    val artist: String?,
    val album: String?,
    val title: String?,
    val trackNumber: Int?,
    val durationSec: Int?,
    val mbid: String?,
    val locatorPath: String?,
    val locatorBasename: String?,
)

/** What one stamp writes: nothing, a new row, or a refresh of the row already held. */
internal sealed interface WitnessWrite {
    /** The row is live, un-orphaned and byte-identical to the merged evidence: no write, no bump. */
    data object Skip : WitnessWrite

    /** No row yet: [entity] is created from the evidence as-is. */
    data class Insert(val entity: NetworkTrackWitnessEntity) : WitnessWrite

    /** A row exists: [entity] is it, merged, re-tiered, un-ghosted, un-orphaned and bumped. */
    data class Update(val entity: NetworkTrackWitnessEntity) : WitnessWrite
}

/**
 * The one stamp rule, shared by [NetworkTrackWitnessDao.upsertWitness] and
 * [NetworkTrackWitnessDao.upsertWitnesses]: merge [evidence] over [existing] (a fresh non-null value
 * wins, a null keeps what the row held), recompute the tier from the merged evidence, and decide the
 * write. See [NetworkTrackWitnessDao.upsertWitness] for the merge, clearing and elision contract.
 */
internal fun decideWitnessWrite(
    existing: NetworkTrackWitnessEntity?,
    serverId: String,
    lane: ServerLane,
    evidence: NetworkTrackWitnessEvidence,
    atMs: Long,
): WitnessWrite {
    val mergedArtist = evidence.artist ?: existing?.artist
    val mergedAlbum = evidence.album ?: existing?.album
    val mergedTitle = evidence.title ?: existing?.title
    val mergedTrackNumber = evidence.trackNumber ?: existing?.trackNumber
    val mergedDurationSec = evidence.durationSec ?: existing?.durationSec
    val mergedMbid = evidence.mbid ?: existing?.mbid
    val mergedLocatorPath = evidence.locatorPath ?: existing?.locatorPath
    val mergedLocatorBasename = evidence.locatorBasename ?: existing?.locatorBasename
    val tier = NetworkTrackWitnessResolver.tierFor(
        mbid = mergedMbid,
        shadow = NetworkTrackWitnessResolver.ShadowTuple(
            artist = mergedArtist,
            album = mergedAlbum,
            title = mergedTitle,
            trackNumber = mergedTrackNumber,
            durationSec = mergedDurationSec,
        ),
    )
    if (existing == null) {
        return WitnessWrite.Insert(
            NetworkTrackWitnessEntity(
                serverId = serverId,
                lane = lane,
                nativeId = evidence.nativeId,
                artist = mergedArtist,
                album = mergedAlbum,
                title = mergedTitle,
                trackNumber = mergedTrackNumber,
                durationSec = mergedDurationSec,
                mbid = mergedMbid,
                locatorPath = mergedLocatorPath,
                locatorBasename = mergedLocatorBasename,
                witnessTier = tier,
                lastWitnessedAtMs = atMs,
            ),
        )
    }
    if (!existing.ghost &&
        existing.orphanedSinceMs == null &&
        existing.lane == lane &&
        existing.artist == mergedArtist &&
        existing.album == mergedAlbum &&
        existing.title == mergedTitle &&
        existing.trackNumber == mergedTrackNumber &&
        existing.durationSec == mergedDurationSec &&
        existing.mbid == mergedMbid &&
        existing.locatorPath == mergedLocatorPath &&
        existing.locatorBasename == mergedLocatorBasename &&
        existing.witnessTier == tier
    ) {
        return WitnessWrite.Skip
    }
    return WitnessWrite.Update(
        existing.copy(
            lane = lane,
            artist = mergedArtist,
            album = mergedAlbum,
            title = mergedTitle,
            trackNumber = mergedTrackNumber,
            durationSec = mergedDurationSec,
            mbid = mergedMbid,
            locatorPath = mergedLocatorPath,
            locatorBasename = mergedLocatorBasename,
            witnessTier = tier,
            orphanedSinceMs = null,
            ghost = false,
            lastWitnessedAtMs = atMs,
        ),
    )
}
