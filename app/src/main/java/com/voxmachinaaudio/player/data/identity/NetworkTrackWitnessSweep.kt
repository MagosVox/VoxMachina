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

package com.voxmachinaaudio.player.data.identity

import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import java.util.concurrent.ConcurrentHashMap

/**
 * Re-resolution / ghosting sweep for the three-witness identity store.
 *
 * **Precedent.** Grace-window orphan clock
 * mirrors [com.voxmachinaaudio.player.data.enrichment.EnrichmentAnchorReconciler]'s
 * own steps 4-5 exactly (stamp the clock on first miss, never restart it on a
 * repeated miss, re-check liveness before any terminal action) — the ONE
 * divergence from that precedent is the terminal action itself: this store's
 * [com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao.setGhost]
 * marks-in-place (no destructive prune) where [EnrichmentAnchorReconciler]
 * deletes past its own grace window — the `PlaylistRepository.PlaylistEntry`
 * sealed `Resolved`/`Ghost` discriminant idiom, reused verbatim in law.
 *
 * **Grace window — named constant choice.** [GRACE_WINDOW_MS] mirrors
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.orphanedSinceMs]'s
 * own "5 days" window — the same order-of-magnitude tolerance for transient absence
 * (a server offline for a maintenance window, a rescan mid-flight) applies
 * here; the existing precedent's constant is adopted rather than inventing a
 * second one.
 *
 * **Triggers wired (both named, not exhaustive — see this class's own
 * "Scoped trigger cohort" note below):**
 * 1. [markObservedAbsent] — a consumer that persisted a `(serverId, nativeId)`
 *    pair across a process boundary observes the SERVER ITSELF report the id
 *    unknown (Subsonic `error.code=70` DATA_NOT_FOUND on `scrobble.view`,
 *    the [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionPass]
 *    healing path). Always a background pass (a WorkManager wake), never the
 *    prewarm/gapless critical path.
 * 2. [sweepAgedOrphans] — [com.voxmachinaaudio.player.network.library.NetworkSourceCoordinator]'s
 *    own enrollment-reconnect edge (an [com.voxmachinaaudio.player.network.library.ServerAvailability]
 *    transition from UNREACHABLE to REACHABLE) re-checks every row this
 *    server already has clocked and ghosts whichever has now aged past
 *    [GRACE_WINDOW_MS] — idempotent, cheap (no new browse I/O), and exactly
 *    the moment a listener would expect stale identities to finally resolve
 *    or be honestly marked lost.
 *
 * **Scoped trigger cohort (named, not silently narrowed).** A further generic
 * trigger, "server-observed absence (browse 404 / resolve-time)", is not wired.
 * Neither built [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]
 * nor [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource]
 * currently exposes a "this browse pass completed and here is the FULL set of
 * ids the server returned" signal upward — each browse page only ever adds
 * evidence (via `stampNetworkTracks`'s live-clears-the-clock upsert), it never
 * reports what was ABSENT from a page relative to the store's full row set
 * for that server. Building that signal would require a new cross-cutting
 * `LibrarySource` browse-completion contract (no speculative abstractions).
 * The two triggers above are the concrete,
 * load-bearing instances the codebase can support today without one.
 */
internal class NetworkTrackWitnessSweep(
    private val witnessDao: NetworkTrackWitnessDao,
    private val graceWindowMs: Long = GRACE_WINDOW_MS,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    /**
     * Trigger (1) — a single `(serverId, nativeId)` pair the caller just
     * observed the SERVER ITSELF report unknown. Stamps
     * [com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity.orphanedSinceMs]
     * if unset (no-op if already clocked from an earlier miss — the DAO's own
     * `IS NULL` guard), then immediately re-checks whether THIS row has now
     * aged past [graceWindowMs] and ghosts it if so (a row whose absence was
     * first observed long enough ago, on a caller that only just now got
     * around to reporting it, should not need a SECOND miss to ghost).
     *
     * No-op if no row exists for `(serverId, nativeId)` — nothing to clock.
     *
     * **[NetworkTrackWitnessDao.setGhost] is passed the `orphanedSinceMs`
     * THIS call just read (or just stamped), never re-read after the fact.**
     * A concurrent browse-time re-observation of the SAME row between this
     * read and the `setGhost` write would clear the clock first — the DAO's
     * own optimistic-concurrency guard then no-ops the ghost write rather
     * than marking a row the browse just proved live. See that method's own
     * KDoc for the full TOCTOU account.
     */
    suspend fun markObservedAbsent(serverId: String, nativeId: String) {
        if (!inFlight.add(serverId)) return
        try {
            val row = witnessDao.byServerAndNativeId(serverId, nativeId) ?: return
            if (row.ghost) return
            val atMs = nowMs()
            if (row.orphanedSinceMs == null) {
                witnessDao.setOrphanedSinceIfUnset(row.rowId, atMs)
            }
            val effectiveOrphanedSince = row.orphanedSinceMs ?: atMs
            if (atMs - effectiveOrphanedSince >= graceWindowMs) {
                witnessDao.setGhost(row.rowId, effectiveOrphanedSince)
            }
        } finally {
            inFlight.remove(serverId)
        }
    }

    /**
     * Trigger (2) — re-checks every already-clocked, not-yet-ghosted row for
     * [serverId] and ghosts whichever has aged past [graceWindowMs]. Rows
     * with no orphan clock set (still live, or never orphaned) are untouched
     * — this pass NEVER stamps a fresh clock on its own (only [markObservedAbsent]
     * or a live browse-time re-stamp clearing it does that); it only advances
     * already-orphaned rows toward ghosting.
     *
     * **Same per-row TOCTOU guard as [markObservedAbsent].** Each
     * row's own `it.orphanedSinceMs` (read by THIS pass's own [NetworkTrackWitnessDao.allForServer]
     * read) is threaded into [NetworkTrackWitnessDao.setGhost] as the
     * expected value — a row a concurrent browse re-observes and clears
     * between this read and the per-row write is skipped, not ghosted.
     * [NetworkTrackWitnessDao.allForServer] is a paged keyset read, not one snapshot: a row a concurrent
     * `reKeyServer` moves into this server while the pass runs may be missed by this pass. The sweep
     * the re-attachment signal triggers is dropped while this pass is in flight, so the row is next
     * seen at the next reconnect-edge sweep or re-attachment for this server: a delayed ghosting,
     * never a wrong one. The guard on `orphanedSinceMs` is unchanged.
     */
    suspend fun sweepAgedOrphans(serverId: String) {
        if (!inFlight.add(serverId)) return
        try {
            val atMs = nowMs()
            witnessDao.allForServer(serverId)
                .filter { !it.ghost && it.orphanedSinceMs != null }
                .filter { atMs - it.orphanedSinceMs!! >= graceWindowMs }
                .forEach { witnessDao.setGhost(it.rowId, it.orphanedSinceMs!!) }
        } finally {
            inFlight.remove(serverId)
        }
    }

    internal companion object {
        /** See class KDoc "Grace window" paragraph. */
        const val GRACE_WINDOW_MS: Long = 5L * 24L * 60L * 60L * 1000L

        /**
         * Single-flight-per-server re-entrant guard, held on the COMPANION (genuinely
         * process-wide, matching this class's own KDoc claim of [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.ensureWired]-
         * style process-grain parity, which an instance-scoped set would never
         * actually deliver). [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionPass.submitSubsonic]
         * constructs a FRESH [NetworkTrackWitnessSweep] on every invocation
         * (no cross-invocation instance to share a guard through) — with the
         * guard instance-scoped, two concurrent drain passes for the SAME
         * `serverId` would each get their OWN empty set and both proceed,
         * silently defeating the "idempotent, re-entrant-guarded" contract
         * this class's own KDoc promises for exactly that caller. A single
         * process-wide guard closes the gap for every construction site,
         * live or test, without requiring callers to thread a shared
         * instance around.
         */
        private val inFlight = ConcurrentHashMap.newKeySet<String>()

        /** Test-only — clears the process-wide guard between test cases
         *  (a raw JVM companion-object
         *  static survives Robolectric's per-class shadow reset). Every
         *  test touching [NetworkTrackWitnessSweep] calls this in `@Before`. */
        @kotlin.jvm.JvmStatic
        internal fun resetForTest() {
            inFlight.clear()
        }
    }
}
