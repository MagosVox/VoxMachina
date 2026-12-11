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
import kotlinx.coroutines.flow.Flow

/**
 * DAO for the logical-song / membership / override tables introduced in
 * schema 10.
 *
 * Operates as a clear-and-rebuild surface: the [rebuildMemberships] transaction
 * is the sole authorized author of `logical_song` and `song_logical_membership`
 * rows. Override tables (`song_split_override`, `user_dedup_overrides`) are
 * authored by user-driven UI and read here.
 */
@Dao
interface LogicalSongDao {


    /**
     * Returns the fingerprint for a logical-song row by its primary key, or
     * null if no such row exists.
     *
     * Consumed by `SanctumWriter`'s song-witness snapshotter as the second step of the two-query fingerprint
     * resolution path: `song_logical_membership.logicalSongId` → this query.
     */
    @Query("SELECT fingerprint FROM logical_song WHERE id = :logicalSongId")
    suspend fun fingerprintForLogicalSongId(logicalSongId: Long): String?

    /**
     * One bounded page of [allMembershipsFlow]: the rows after [afterId] in `songId` order (2 columns,
     * no text: 32 B a row, 5000 rows is 0.16 MB).
     */
    @Query("SELECT * FROM song_logical_membership WHERE songId > :afterId ORDER BY songId LIMIT :limit")
    suspend fun membershipsPage(afterId: Long, limit: Int): List<SongLogicalMembershipEntity>

    /**
     * Reactive snapshot of all memberships. Used by the ViewModel-layer
     * resolver and by the logical-view feed to project canonical-copy policy
     * over [com.voxmachinaaudio.player.data.LibrarySyncManager.songs].
     *
     * One `List` per emission: [membershipsPage] pages drained in `songId` order, re-read on every
     * committed change to the table ([membershipCountFlow] is the ticker; its value is never used).
     * A drain that straddles [rebuildMemberships] can hold rows of both generations; the rebuild's
     * commit is itself a change, so the next emission re-reads the whole new generation.
     */
    fun allMembershipsFlow(): Flow<List<SongLogicalMembershipEntity>> =
        tickerDrain(membershipCountFlow()) {
            drainKeyset(NARROW_PAGE_SIZE, { it.songId }, ::membershipsPage)
        }

    /**
     * Reactive count of memberships. Drives the Library overflow toggle's
     * live-default predicate: ON iff any membership row exists. Also the change ticker of
     * [allMembershipsFlow]: one emission per committed change to the table, whatever the count.
     */
    @Query("SELECT COUNT(*) FROM song_logical_membership")
    fun membershipCountFlow(): Flow<Int>

    /**
     * Reactive snapshot of all user dedup overrides. Used by the canonical-
     * copy policy projection at view-query time.
     */
    @Query("SELECT * FROM user_dedup_overrides")
    fun allUserDedupOverridesFlow(): Flow<List<UserDedupOverrideEntity>>

    /**
     * Reactive snapshot of all `song_split_override` rows. Used by the
     * Manage Duplicates UI to render a "split-marked" state on rows that
     * carry a pending split.
     */
    @Query("SELECT * FROM song_split_override")
    fun allSplitOverridesFlow(): Flow<List<SongSplitOverrideEntity>>

    /**
     * Count of `song_split_override` rows whose songId is NOT yet a
     * singleton in `song_logical_membership` — i.e., the split intent
     * is registered but the next [rebuildMemberships] has not yet
     * applied it.
     *
     * **SQL:** count
     * of `song_split_override` rows where the song is not the sole
     * member of its current logical group. The correlated subquery is
     * bounded by the typical group size (≤10 in practice); at 100k
     * songs the full evaluation is sub-100ms on a mid-range device.
     *
     * Drives the Manage Duplicates pending-splits hint:
     * "*N split(s) pending — Run Dedup to apply.*"
     */
    @Query(
        "SELECT COUNT(*) FROM song_split_override sso WHERE NOT EXISTS (" +
            "SELECT 1 FROM song_logical_membership slm " +
            "WHERE slm.songId = sso.songId AND " +
            "(SELECT COUNT(*) FROM song_logical_membership " +
            " WHERE logicalSongId = slm.logicalSongId) = 1" +
            ")"
    )
    fun pendingSplitsCountFlow(): Flow<Int>

    /**
     * Returns all fingerprints for logical songs that have at least one current
     * [SongLogicalMembershipEntity] row (i.e., at least one live [SongEntity] maps to them).
     *
     * Consumed by `SanctumReconciler` to compute
     * the set of fingerprints currently present in the library. Fingerprints with no
     * surviving membership row are excluded — the orphan-cleaned-up case is handled
     * correctly by the INNER JOIN semantics.
     *
     * Read as [fingerprintsPage] pages in fingerprint order ([drainKeysetBy]); a [rebuildMemberships]
     * commit that falls between two pages can leave a list of both generations, which the
     * reconciler tolerates (a fingerprint wrongly missing for one pass only advances a memo that
     * needs several scans and 30 days to graduate, and the next pass reads the new generation whole).
     */
    suspend fun selectAllFingerprints(): List<String> =
        drainKeysetBy(NARROW_PAGE_SIZE, TEXT_KEYSET_START, { it }, ::fingerprintsPage)

    /**
     * One bounded page of [selectAllFingerprints]: the distinct fingerprints after [afterFingerprint]
     * in fingerprint order. A fingerprint is `title|artist|duration bucket`, never empty, so the
     * empty-string seed ([TEXT_KEYSET_START]) sorts below every one.
     */
    @Query(
        "SELECT DISTINCT ls.fingerprint FROM logical_song ls " +
            "INNER JOIN song_logical_membership slm ON slm.logicalSongId = ls.id " +
            "WHERE ls.fingerprint > :afterFingerprint ORDER BY ls.fingerprint LIMIT :limit"
    )
    suspend fun fingerprintsPage(afterFingerprint: String, limit: Int): List<String>

    @Query("SELECT * FROM song_logical_membership WHERE songId = :songId")
    suspend fun membershipForSong(songId: Long): SongLogicalMembershipEntity?

    /**
     * Logical-song rows with no member. Used by tests; the rebuild transaction
     * also implicitly avoids creating orphans (it only inserts groups with
     * >= 1 member).
     */
    @Query(
        "SELECT * FROM logical_song WHERE id NOT IN " +
            "(SELECT DISTINCT logicalSongId FROM song_logical_membership)"
    )
    suspend fun orphanLogicalSongs(): List<LogicalSongEntity>

    @Query("SELECT * FROM song_split_override")
    suspend fun allSplitOverrides(): List<SongSplitOverrideEntity>

    @Query("SELECT * FROM user_dedup_overrides")
    suspend fun allUserDedupOverrides(): List<UserDedupOverrideEntity>

    @Query("SELECT * FROM user_dedup_overrides WHERE fingerprint = :fingerprint")
    suspend fun userDedupOverride(fingerprint: String): UserDedupOverrideEntity?


    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSplitOverride(entity: SongSplitOverrideEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertUserDedupOverride(entity: UserDedupOverrideEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertLogicalSong(entity: LogicalSongEntity): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMembership(entity: SongLogicalMembershipEntity)

    @Query("DELETE FROM song_logical_membership")
    suspend fun deleteAllMemberships()

    @Query("DELETE FROM logical_song")
    suspend fun deleteAllLogicalSongs()

    @Query("DELETE FROM user_dedup_overrides")
    suspend fun deleteAllUserDedupOverrides()

    @Query("DELETE FROM song_split_override WHERE songId = :songId")
    suspend fun deleteSplitOverride(songId: Long)

    @Query("DELETE FROM song_split_override")
    suspend fun deleteAllSplitOverrides()

    /**
     * Every song's grouping projection. Read whole, on purpose: its only caller is [rebuildMemberships],
     * whose first statements are DELETEs, so the read runs inside that transaction's write lock and no
     * other writer can commit between the cursor's refills.
     */
    @Query("SELECT id, title, artist, durationMs FROM songs")
    suspend fun allSongsForGrouping(): List<SongForGrouping>

    /**
     * Clear-and-rebuild grouping pass. Atomic in a Room `@Transaction`:
     *
     *  1. DELETE all memberships (CASCADE has nothing left to do here).
     *  2. DELETE all logical_song rows (orphan cleanup is implicit:
     *     anything we don't re-insert in step 4 simply does not exist).
     *  3. Read full songs table + split overrides snapshot.
     *  4. Insert one logical_song per non-empty fingerprint bucket and per
     *     split-override singleton, then insert each member's
     *     song_logical_membership row.
     *
     * Canonical-copy selection (override / bitDepth / dateModified) is a
     * view-time concern; this pass only writes membership.
     *
     * `user_dedup_overrides` is NOT consulted here — it's view-layer policy.
     *
     * Transaction-isolation note: Room `@Transaction` uses SQLite DEFERRED
     * isolation. Step 3 reads `songs` and `song_split_override` as two
     * sequential queries within the same transaction. **Concurrency:** with the Manage Duplicates UI
     * providing user-driven writers on `song_split_override` and
     * `user_dedup_overrides`, this method MUST NOT be called directly from
     * production code paths. Production callers go through
     * [com.voxmachinaaudio.player.data.MusicRepository.runDedupSerialized],
     * which holds `MusicRepository.dedupWriteMutex` for the duration of
     * the rebuild and serializes against the two UI writers
     * ([com.voxmachinaaudio.player.data.MusicRepository.writeSplitOverrideSerialized]
     * and [com.voxmachinaaudio.player.data.MusicRepository.writeUserDedupOverrideSerialized]).
     * `BEGIN IMMEDIATE` is not used because its retry-on-
     * contention semantics would force a backoff loop at every UI write
     * site — a defect surface the Mutex avoids cleanly with simple back-
     * pressure. Direct DAO calls remain available for instrumented
     * tests and `MigrationTestHelper` fixtures that have no Repository in
     * scope.
     *
     * The canonical-copy projection is four-source (memberships × overrides ×
     * toggle × **canonical preference**) — see
     * [com.voxmachinaaudio.player.data.MusicRepository.applyCanonicalCopyPolicy]
     * for the live policy.
     */
    @Transaction
    suspend fun rebuildMemberships(onProgress: ((current: Int, total: Int) -> Unit)? = null) {
        deleteAllMemberships()
        deleteAllLogicalSongs()

        val songs = allSongsForGrouping()
        val splitIds: Set<Long> = allSplitOverrides().map { it.songId }.toSet()
        val total = songs.size
        onProgress?.invoke(0, total)

        // Buckets for non-split songs, keyed by fingerprint. LinkedHashMap to
        // make insertion order deterministic for tests/debug logs.
        val buckets = LinkedHashMap<String, MutableList<SongForGrouping>>()
        val splitMembers = ArrayList<SongForGrouping>()

        // Emit progress every ~1% of total work, minimum every 50 songs, so
        // very small libraries still get a smooth-looking bar.
        val progressStride = (total / 100).coerceAtLeast(50)
        var processed = 0
        for (song in songs) {
            val fp = com.voxmachinaaudio.player.data.dedup.computeFingerprint(song)
            if (song.id in splitIds) {
                splitMembers.add(song)
            } else {
                buckets.getOrPut(fp) { ArrayList() }.add(song)
            }
            processed++
            if (processed % progressStride == 0) onProgress?.invoke(processed, total)
        }

        // Insert non-split groups first.
        for ((fp, members) in buckets) {
            if (members.isEmpty()) continue
            val groupId = insertLogicalSong(LogicalSongEntity(fingerprint = fp))
            for (m in members) {
                insertMembership(SongLogicalMembershipEntity(songId = m.id, logicalSongId = groupId))
            }
        }

        // Then insert one singleton group per split-override member.
        for (m in splitMembers) {
            val fp = com.voxmachinaaudio.player.data.dedup.computeFingerprint(m)
            val groupId = insertLogicalSong(LogicalSongEntity(fingerprint = fp))
            insertMembership(SongLogicalMembershipEntity(songId = m.id, logicalSongId = groupId))
        }
        onProgress?.invoke(total, total)
    }
}
