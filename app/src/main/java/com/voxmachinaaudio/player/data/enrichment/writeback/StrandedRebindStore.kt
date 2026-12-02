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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

private val Context.strandedRebindDataStore by preferencesDataStore(name = "stranded_rebinds")

/**
 * A single durable "stranded rebind" record.
 *
 * Recorded by [TagWriteBackOrchestrator.rebind] whenever its coupled
 * re-anchor guard finds a sibling table's destination `songId` occupied and
 * skips ALL re-anchors for this motion (see that method's own KDoc,
 * "Coupled re-anchor"). The row [request.songId][WriteBackRequest.songId]
 * ([staleSongId] here) stays revert-reachable at its OLD id, but the write
 * itself DID land at [intendedSongId] (the post-swap, re-read id
 * [com.voxmachinaaudio.player.data.enrichment.writeback.LibraryReReadPort]
 * actually observed) — a listener's [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator]/UI
 * consulting only the CURRENT `songId` for this track would never find the
 * backup row at all, unless it (or a future reconciliation pass) also
 * checks this ledger.
 */
data class StrandedRebindEntry(
    /** The `songId` [EnrichmentEntity]'s backup/loudness/sidecar rows are
     *  STILL anchored at (the pre-write id) — the id an ordinary
     *  [EnrichmentDao.findBySongId] lookup by the CURRENT song identity
     *  will silently miss. */
    val staleSongId: Long,
    /** The `songId` [LibraryReReadPort] actually observed post-swap — the
     *  id the track NOW lives at, and the destination the skipped
     *  re-anchor would have moved the backup/loudness/sidecar rows to had
     *  the sibling-table collision not blocked it. */
    val intendedSongId: Long,
    /** Free-text diagnostic — which sibling table(s) were occupied at
     *  [intendedSongId] (mirrors [TagWriteBackOrchestrator.rebind]'s own
     *  `Log.w` message content, kept here too so the durable record is
     *  self-explanatory without cross-referencing logcat). */
    val reason: String,
    val recordedAtMs: Long,
)

/**
 * Port [TagWriteBackOrchestrator] depends on — same fakeable-seam idiom as
 * [PendingSwapStorePort]/[DocumentWritePort]/[AudioPayloadWitness] (this
 * project carries no mocking framework; see [TagWorkerPort]'s own KDoc for
 * why). [StrandedRebindStore] is the sole production implementation, backed
 * by a `Preferences` DataStore; test fakes implement this same interface
 * against an in-memory list. [NoOp] is the wiring-optional default — see
 * its own KDoc.
 */
interface StrandedRebindStorePort {
    /** See [StrandedRebindStore.record]. */
    suspend fun record(entry: StrandedRebindEntry)

    /** See [StrandedRebindStore.findByStaleSongId]. */
    suspend fun findByStaleSongId(staleSongId: Long): List<StrandedRebindEntry>

    /** See [StrandedRebindStore.all]. */
    suspend fun all(): List<StrandedRebindEntry>

    /** See [StrandedRebindStore.clear]. */
    suspend fun clear(staleSongId: Long, intendedSongId: Long)

    companion object {
        /**
         * The default when no explicit, real (`Context`-backed)
         * [StrandedRebindStore] is supplied — so existing construction sites
         * need not thread a new dependency through. A
         * caller that never wires a real store loses ONLY the durable
         * surfacing — the `Log.w` at the collision site
         * ([TagWriteBackOrchestrator.rebind]) still fires unconditionally.
         * Production wiring: `MainActivity`'s `EnrichmentReviewViewModel`
         * factory.
         */
        val NoOp: StrandedRebindStorePort = object : StrandedRebindStorePort {
            override suspend fun record(entry: StrandedRebindEntry) = Unit
            override suspend fun findByStaleSongId(staleSongId: Long): List<StrandedRebindEntry> = emptyList()
            override suspend fun all(): List<StrandedRebindEntry> = emptyList()
            override suspend fun clear(staleSongId: Long, intendedSongId: Long) = Unit
        }
    }
}

/**
 * DataStore-backed durable ledger of stranded rebind collisions. Mirrors
 * [PendingSwapStore]'s own "DataStore, not Room"
 * rationale verbatim: a small, bounded, non-relational persisted
 * collection needs durability across a process restart, not a new Room
 * table/DAO/migration surface — this codebase's own schema-discipline
 * ("schema bumps at release tags only") makes a `Preferences` DataStore the
 * correct-weight tool for a diagnostic ledger this narrow.
 *
 * **Not itself a reconciliation UI.** This class only makes the stranded
 * mapping DURABLE and QUERYABLE ([findByStaleSongId]/[all]) — a future
 * revert-UI surface (or a startup reconciliation pass, mirroring
 * [SwapMarkerRecovery]'s own precedent) is what would actually ACT on an
 * entry here (e.g. offering "resolve now" once the sibling table's
 * destination frees up, or surfacing "this track's undo history moved to a
 * different id"). Building that consumer is out of this class's scope.
 */
class StrandedRebindStore(private val context: Context) : StrandedRebindStorePort {

    private val keyEntries = stringPreferencesKey("entries")

    /**
     * Records [entry], deduped by the `(staleSongId, intendedSongId)` pair
     * (a second `record` for the SAME pair replaces the first — the same
     * collision recurring across repeated attempts for the same song is one
     * fact, not a growing list). Suspends until the write is durable.
     */
    override suspend fun record(entry: StrandedRebindEntry) {
        context.strandedRebindDataStore.edit { prefs ->
            val current = parseEntries(prefs[keyEntries] ?: "[]").toMutableList()
            current.removeAll { it.staleSongId == entry.staleSongId && it.intendedSongId == entry.intendedSongId }
            current.add(entry)
            prefs[keyEntries] = serializeEntries(current)
        }
    }

    /** Every stranded entry currently recorded for [staleSongId] — the
     *  lookup a future revert-UI/reconciliation caller consults before
     *  trusting an ordinary [EnrichmentDao.findBySongId] miss as "nothing
     *  to revert" for a track whose CURRENT id diverged from where its
     *  backup actually lives. */
    override suspend fun findByStaleSongId(staleSongId: Long): List<StrandedRebindEntry> =
        all().filter { it.staleSongId == staleSongId }

    /** Every currently-recorded stranded entry — the overwhelming common
     *  case is empty (the sibling-table collision this ledger exists for
     *  is rare — see [TagWriteBackOrchestrator.rebind]'s own KDoc). One-shot
     *  suspend read, no live collecting scope needed (mirrors
     *  [PendingSwapStore.all]). */
    override suspend fun all(): List<StrandedRebindEntry> =
        parseEntries(context.strandedRebindDataStore.data.first()[keyEntries] ?: "[]")

    /** Removes the entry keyed by `(staleSongId, intendedSongId)`, once a
     *  future reconciliation pass has actually resolved it. A no-op (not an
     *  error) if no such entry exists — mirrors [PendingSwapStore.clear]'s
     *  own idempotent-no-op-on-absence posture. */
    override suspend fun clear(staleSongId: Long, intendedSongId: Long) {
        context.strandedRebindDataStore.edit { prefs ->
            val current = parseEntries(prefs[keyEntries] ?: "[]").toMutableList()
            current.removeAll { it.staleSongId == staleSongId && it.intendedSongId == intendedSongId }
            prefs[keyEntries] = serializeEntries(current)
        }
    }

    private fun serializeEntries(entries: List<StrandedRebindEntry>): String {
        val arr = JSONArray()
        entries.forEach { entry ->
            val obj = JSONObject()
            obj.put("staleSongId", entry.staleSongId)
            obj.put("intendedSongId", entry.intendedSongId)
            obj.put("reason", entry.reason)
            obj.put("recordedAtMs", entry.recordedAtMs)
            arr.put(obj)
        }
        return arr.toString()
    }

    /** Fails safe on unparseable/corrupt JSON — treated as empty, mirroring
     *  [PendingSwapStore.parseMarkers]'s own catch-and-empty posture; a
     *  corrupt diagnostic ledger must never crash startup, and this ledger
     *  is itself a diagnostic surfacing aid, not the source of truth for
     *  any invariant (the backup row's OWN `songId` column remains the
     *  ground truth this ledger merely helps a future reconciler FIND). */
    private fun parseEntries(json: String): List<StrandedRebindEntry> = try {
        val arr = JSONArray(json)
        (0 until arr.length()).map { i ->
            val obj = arr.getJSONObject(i)
            StrandedRebindEntry(
                staleSongId = obj.getLong("staleSongId"),
                intendedSongId = obj.getLong("intendedSongId"),
                reason = obj.getString("reason"),
                recordedAtMs = obj.getLong("recordedAtMs"),
            )
        }
    } catch (e: Exception) {
        emptyList()
    }

    companion object {
        /** Test-only teardown — clears the persisted ledger. Mirrors
         *  [PendingSwapStore.clearAllForTest]'s own Robolectric-survives-
         *  across-tests rationale. */
        suspend fun clearAllForTest(context: Context) {
            context.strandedRebindDataStore.edit { prefs -> prefs.clear() }
        }
    }
}
