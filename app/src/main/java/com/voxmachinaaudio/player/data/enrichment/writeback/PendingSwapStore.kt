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

private val Context.pendingSwapDataStore by preferencesDataStore(name = "pending_swaps")

/**
 * A single durable in-flight-swap marker.
 *
 * Names the EXACT in-flight [SafDocumentWritePort.swap] call a marker was
 * recorded for, captured BEFORE the destructive delete-original half of that
 * call — see [TagWriteBackOrchestrator]'s own wiring for the full lifecycle
 * (record before swap; clear on Promoted/OriginalUntouched; left pending on
 * OrphanedNeedsRecovery for [SwapMarkerRecovery] to resolve on next startup).
 *
 * [documentUriKey] is deliberately the SAME string [WriteBackLock.withLock]
 * keys its per-file lock on ([WriteBackRequest.documentUri.toString()]) —
 * one shared identity for "this file's in-flight motion" across both the
 * lock and the durable marker.
 */
data class PendingSwapMarker(
    val documentUriKey: String,
    val parentDocumentUri: String,
    val tempName: String,
    val finalDisplayName: String,
    val createdAtMs: Long,
)

/**
 * Port [TagWriteBackOrchestrator]/[SwapMarkerRecovery] depend on — same
 * fakeable-seam idiom as [DocumentWritePort]/[AudioPayloadWitness]/
 * [LibraryReReadPort]/[TagWorkerPort] (this project carries no mocking
 * framework; see [TagWorkerPort]'s own KDoc for why). [PendingSwapStore] is
 * the sole production implementation, backed by a `Preferences` DataStore;
 * test fakes implement this same interface against an in-memory list.
 */
interface PendingSwapStorePort {
    /** See [PendingSwapStore.record]. */
    suspend fun record(marker: PendingSwapMarker)

    /** See [PendingSwapStore.clear]. */
    suspend fun clear(documentUriKey: String)

    /** See [PendingSwapStore.all]. */
    suspend fun all(): List<PendingSwapMarker>
}

/**
 * DataStore-backed durable ledger of in-flight [SafDocumentWritePort.swap]
 * calls.
 *
 * **Why a marker at all.** [SafDocumentWritePort.swap]
 * deletes the original document, then renames the temp into its place. If
 * the process dies in that window, a self-identifying `.vmstmp` orphan is
 * left and the original is gone. [SafDocumentWritePort.recoverOrphanedTemps]
 * already resolves that orphan correctly — GIVEN a parent directory URI to
 * look in. Deriving that parent-directory set at startup from a JOIN to the
 * mutable `songs` table is unsuitable (a delisted song's temp would
 * be lost forever); deriving it from every known library root is also
 * unsuitable (a bare tree-root URI throws in `getDocumentId`, silently
 * skipping recovery). This store instead persists the CORRECTLY-SHAPED
 * document parent URI [TagWriteBackOrchestrator] already has in hand at
 * write time ([WriteBackRequest.parentDocumentUri]) — recovery then never
 * depends on the mutable `songs` table and never has to handle a bare tree
 * URI.
 *
 * **DataStore, not Room (deliberate).** A durable marker needs to survive a
 * process crash between "record" and "clear" — a `Preferences` DataStore's
 * `edit{}` already gives that durability with no schema/migration surface at
 * all, unlike a new Room table/DAO/migration would. Mirrors
 * [com.voxmachinaaudio.player.persistence.EqPresetStore]'s own
 * single-`stringPreferencesKey`-holding-a-JSON-array idiom for a small,
 * bounded, non-relational persisted collection.
 *
 * **`record`/`clear` durability contract.** Both `await` the DataStore
 * `edit{}` call before returning — [TagWriteBackOrchestrator] relies on this:
 * the marker MUST be durable on disk before the destructive
 * [SafDocumentWritePort.swap] call is ever made, or a crash in the gap
 * between "recorded" and "actually durable" would defeat the entire point of
 * this store.
 */
class PendingSwapStore(private val context: Context) : PendingSwapStorePort {

    private val keyMarkers = stringPreferencesKey("markers")

    /**
     * Records [marker], deduped by [PendingSwapMarker.documentUriKey] (a
     * second `record` for the same key REPLACES the first — this orchestrator
     * only ever holds one in-flight swap per document at a time, per
     * [WriteBackLock]'s own per-key serialization, so a stale prior entry for
     * the same key can only be a leftover from an earlier, already-resolved
     * motion). Suspends until the write is durable.
     */
    override suspend fun record(marker: PendingSwapMarker) {
        context.pendingSwapDataStore.edit { prefs ->
            val current = parseMarkers(prefs[keyMarkers] ?: "[]").toMutableList()
            current.removeAll { it.documentUriKey == marker.documentUriKey }
            current.add(marker)
            prefs[keyMarkers] = serializeMarkers(current)
        }
    }

    /** Removes the marker keyed by [documentUriKey], if present. Suspends
     *  until the write is durable. A no-op (not an error) if no marker for
     *  that key exists — mirrors [DocumentWritePort.reap]'s own
     *  idempotent-no-op-on-absence posture. */
    override suspend fun clear(documentUriKey: String) {
        context.pendingSwapDataStore.edit { prefs ->
            val current = parseMarkers(prefs[keyMarkers] ?: "[]").toMutableList()
            current.removeAll { it.documentUriKey == documentUriKey }
            prefs[keyMarkers] = serializeMarkers(current)
        }
    }

    /** All currently-pending markers — the overwhelming common case is
     *  empty (no writes ever attempted, or every attempted write resolved
     *  cleanly). One-shot suspend read, no live collecting scope needed. */
    override suspend fun all(): List<PendingSwapMarker> =
        parseMarkers(context.pendingSwapDataStore.data.first()[keyMarkers] ?: "[]")

    private fun serializeMarkers(markers: List<PendingSwapMarker>): String {
        val arr = JSONArray()
        markers.forEach { marker ->
            val obj = JSONObject()
            obj.put("documentUriKey", marker.documentUriKey)
            obj.put("parentDocumentUri", marker.parentDocumentUri)
            obj.put("tempName", marker.tempName)
            obj.put("finalDisplayName", marker.finalDisplayName)
            obj.put("createdAtMs", marker.createdAtMs)
            arr.put(obj)
        }
        return arr.toString()
    }

    /** Fails safe on unparseable/corrupt JSON — treated as empty, mirroring
     *  [com.voxmachinaaudio.player.persistence.EqPresetStore.parsePresets]'s
     *  own catch-and-empty posture; a corrupt ledger must never crash
     *  startup, and losing a durable marker to an unparseable ledger is a
     *  pre-existing data-integrity anomaly this function does not try to
     *  repair (same posture as [mergeAppliedJson][com.voxmachinaaudio.player.data.enrichment.review.mergeAppliedJson]'s
     *  own fail-safe note). */
    private fun parseMarkers(json: String): List<PendingSwapMarker> = try {
        val arr = JSONArray(json)
        (0 until arr.length()).map { i ->
            val obj = arr.getJSONObject(i)
            PendingSwapMarker(
                documentUriKey = obj.getString("documentUriKey"),
                parentDocumentUri = obj.getString("parentDocumentUri"),
                tempName = obj.getString("tempName"),
                finalDisplayName = obj.getString("finalDisplayName"),
                createdAtMs = obj.getLong("createdAtMs"),
            )
        }
    } catch (e: Exception) {
        emptyList()
    }

    companion object {
        /** Test-only teardown — clears the persisted ledger. Mirrors
         *  [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.clearAllForTest]'s
         *  own Robolectric-survives-across-tests rationale: DataStore's
         *  `preferencesDataStore` delegate is a process-wide, file-name-keyed
         *  singleton cache that outlives a single Robolectric test method —
         *  Gradle commonly reuses one JVM test worker across multiple test
         *  classes, so a marker left over from an EARLIER suite's test (or
         *  even the SAME suite's own prior test method) would otherwise leak
         *  into a later test's "fresh" [PendingSwapStore] and produce a false
         *  failure with no code defect behind it. */
        suspend fun clearAllForTest(context: Context) {
            context.pendingSwapDataStore.edit { prefs -> prefs.clear() }
        }

        /**
         * Test-only raw write. Writes
         * [rawJson] verbatim under the SAME `keyMarkers` key [record]/[clear]/[all]
         * use, bypassing [serializeMarkers] entirely. Exists SOLELY so a test
         * can exercise [parseMarkers]'s own corrupt/malformed-JSON fail-safe
         * (`try { ... } catch (e: Exception) { emptyList() }`) — no ordinary
         * production or test path can otherwise reach a genuinely malformed
         * value in this store (every write goes through [serializeMarkers],
         * which always produces valid JSON), and [context.pendingSwapDataStore]
         * itself is a file-private extension property, unreachable from
         * outside this file. Mirrors [clearAllForTest]'s own "test-only
         * companion escape hatch" idiom.
         */
        internal suspend fun writeRawForTest(context: Context, rawJson: String) {
            context.pendingSwapDataStore.edit { prefs ->
                prefs[stringPreferencesKey("markers")] = rawJson
            }
        }
    }
}
