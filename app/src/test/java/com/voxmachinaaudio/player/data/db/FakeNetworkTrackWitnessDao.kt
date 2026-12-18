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

/**
 * In-memory [NetworkTrackWitnessDao] test double — Rite of the Abiding Name,
 * Gate B ("The Three Witnesses"). Backs [upsertWitness]'s default
 * `@Transaction` body (inherited unchanged from the interface — this fake
 * only implements the abstract primitives it composes) with a plain map
 * keyed `(serverId, nativeId)`, matching that column pair's own unique-index
 * contract. [touchCalls] additionally records every [touchExisting]
 * invocation verbatim so a caller can assert exactly what a stamp site
 * attempted to write, independent of whether it landed as an insert or an
 * update.
 */
class FakeNetworkTrackWitnessDao : NetworkTrackWitnessDao {

    data class TouchCall(
        val serverId: String,
        val nativeId: String,
        val lane: ServerLane,
        val artist: String?,
        val album: String?,
        val title: String?,
        val trackNumber: Int?,
        val durationSec: Int?,
        val mbid: String?,
        val locatorPath: String?,
        val locatorBasename: String?,
        val witnessTier: WitnessTier,
        val atMs: Long,
    )

    val touchCalls = mutableListOf<TouchCall>()
    private val rows = mutableMapOf<Pair<String, String>, NetworkTrackWitnessEntity>()
    private var nextRowId = 1L

    override suspend fun touchExisting(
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
    ): Int {
        touchCalls.add(
            TouchCall(
                serverId, nativeId, lane, artist, album, title, trackNumber,
                durationSec, mbid, locatorPath, locatorBasename, witnessTier, atMs,
            ),
        )
        val key = serverId to nativeId
        val existing = rows[key] ?: return 0
        rows[key] = existing.copy(
            lane = lane,
            artist = artist,
            album = album,
            title = title,
            trackNumber = trackNumber,
            durationSec = durationSec,
            mbid = mbid,
            locatorPath = locatorPath,
            locatorBasename = locatorBasename,
            witnessTier = witnessTier,
            orphanedSinceMs = null,
            ghost = false,
            lastWitnessedAtMs = atMs,
        )
        return 1
    }

    private fun recordWrite(e: NetworkTrackWitnessEntity) {
        touchCalls.add(
            TouchCall(
                e.serverId, e.nativeId, e.lane, e.artist, e.album, e.title, e.trackNumber,
                e.durationSec, e.mbid, e.locatorPath, e.locatorBasename, e.witnessTier, e.lastWitnessedAtMs,
            ),
        )
    }

    override suspend fun insertIfAbsent(entity: NetworkTrackWitnessEntity) {
        val key = entity.serverId to entity.nativeId
        if (rows.containsKey(key)) return
        recordWrite(entity)
        rows[key] = entity.copy(rowId = nextRowId++)
    }

    override suspend fun byServerAndNativeIds(serverId: String, nativeIds: List<String>): List<NetworkTrackWitnessEntity> =
        nativeIds.mapNotNull { rows[serverId to it] }

    override suspend fun insertAll(entities: List<NetworkTrackWitnessEntity>) = entities.forEach { insertIfAbsent(it) }

    override suspend fun updateAll(entities: List<NetworkTrackWitnessEntity>) {
        for (e in entities) {
            val key = e.serverId to e.nativeId
            if (key !in rows) continue
            recordWrite(e)
            rows[key] = e
        }
    }

    override suspend fun candidatesByMbid(serverId: String, mbid: String): List<NetworkTrackWitnessEntity> =
        rows.values.filter { it.serverId == serverId && it.mbid == mbid }

    override suspend fun candidatesByShadowTuple(
        serverId: String,
        artist: String?,
        album: String?,
        title: String?,
        trackNumber: Int?,
        durationSec: Int?,
    ): List<NetworkTrackWitnessEntity> = rows.values.filter {
        it.serverId == serverId && it.artist == artist && it.album == album &&
            it.title == title && it.trackNumber == trackNumber && it.durationSec == durationSec
    }

    override suspend fun byServerAndNativeId(serverId: String, nativeId: String): NetworkTrackWitnessEntity? =
        rows[serverId to nativeId]

    override suspend fun deleteExplicit(rowId: Long) {
        rows.entries.removeIf { it.value.rowId == rowId }
    }

    override suspend fun byRowId(rowId: Long): NetworkTrackWitnessEntity? =
        rows.values.firstOrNull { it.rowId == rowId }

    override suspend fun allForServer(serverId: String): List<NetworkTrackWitnessEntity> =
        rows.values.filter { it.serverId == serverId }

    override suspend fun allForServerPage(serverId: String, afterId: Long, limit: Int): List<NetworkTrackWitnessEntity> =
        rows.values.filter { it.serverId == serverId && it.rowId > afterId }.sortedBy { it.rowId }.take(limit)

    override suspend fun setOrphanedSinceIfUnset(rowId: Long, atMs: Long) {
        val entry = rows.entries.firstOrNull { it.value.rowId == rowId } ?: return
        if (entry.value.orphanedSinceMs == null) {
            rows[entry.key] = entry.value.copy(orphanedSinceMs = atMs)
        }
    }

    override suspend fun setGhost(rowId: Long, expectedOrphanedSinceMs: Long) {
        val entry = rows.entries.firstOrNull { it.value.rowId == rowId } ?: return
        // W-C1 optimistic-concurrency guard, mirrored from the real DAO's own
        // WHERE clause — a mismatched (changed/cleared) orphanedSinceMs is a
        // silent no-op, never a forced overwrite.
        if (entry.value.orphanedSinceMs != expectedOrphanedSinceMs) return
        rows[entry.key] = entry.value.copy(ghost = true)
    }

    override fun observeGhostCounts(): kotlinx.coroutines.flow.Flow<List<ServerGhostCount>> =
        kotlinx.coroutines.flow.flowOf(
            rows.values.filter { it.ghost }.groupBy { it.serverId }.map { (serverId, group) -> ServerGhostCount(serverId, group.size) },
        )

    override suspend fun reKeyServer(oldServerId: String, newServerId: String): Int {
        val toRekey = rows.entries.filter { it.value.serverId == oldServerId }.toList()
        toRekey.forEach { (key, entity) ->
            rows.remove(key)
            val newKey = newServerId to entity.nativeId
            rows[newKey] = entity.copy(serverId = newServerId)
        }
        return toRekey.size
    }

    /** Test-only snapshot accessor — all rows across all servers. */
    fun allRows(): List<NetworkTrackWitnessEntity> = rows.values.toList()

    /** Test-only direct mutator — Gate C Veritas W-C1's own race-simulation
     *  seam: forces [NetworkTrackWitnessEntity.orphanedSinceMs] to [value]
     *  WITHOUT going through [setOrphanedSinceIfUnset]'s guard, standing in
     *  for a concurrent live browse-time [upsertWitness] clearing the clock
     *  in the window between a sweep's read and its [setGhost] write. */
    fun forceOrphanedSinceMs(rowId: Long, value: Long?) {
        val entry = rows.entries.firstOrNull { it.value.rowId == rowId } ?: return
        rows[entry.key] = entry.value.copy(orphanedSinceMs = value)
    }
}
