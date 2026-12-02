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

package com.voxmachinaaudio.player.data.enrichment

import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.dedup.fingerprintOf
import com.voxmachinaaudio.player.data.loudness.LoudnessAnchor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Post-rescan self-heal reconciliation pass for `enrichment_records`.
 *
 * **The defect this closes.** [EnrichmentEntity] holds durable, user-authored
 * state (tag-backup blob, applied-fields overlay, revert eligibility) keyed
 * by the VOLATILE `songs.id`. A successful enrichment write re-keys the song
 * (a forced re-read after the SAF swap); the NEXT library sync re-keys it
 * AGAIN via [com.voxmachinaaudio.player.data.db.SongDao.repossessCanonicalKeyAndUpsert],
 * which carries only `song_split_override` across the hop — orphaning the
 * enrichment row (no FK/CASCADE). This reconciler is the
 * missing half `enrichment_records` was designed to mirror from
 * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity].
 *
 * **Cloned from [com.voxmachinaaudio.player.data.loudness.LoudnessAnchorReconciler]
 * — same construction site, same
 * `.drop(1)` `scanGeneration` subscription discipline, same reverse-ambiguity
 * guard, same [LoudnessAnchor.resolve] cascade REUSED VERBATIM (not
 * re-implemented) despite its "Loudness" name — [LoudnessAnchor] is a pure,
 * dependency-free five-column anchor-stamp resolver with no actual coupling
 * to the loudness domain; re-deriving an equivalent resolver here would
 * duplicate a forged mechanism.
 *
 * **The ONE specialization vs. the loudness reconciler — NO immediate delete.**
 * The loudness reconciler deletes an unmatched orphan on the very pass that
 * fails to re-anchor it (a lost LUFS measurement is cheaply re-measurable).
 * [EnrichmentEntity.backupTagBlob] is NOT cheaply re-derivable — it is the
 * ONLY surviving copy of the pre-write tags — so an orphan here
 * instead gets a **5-day grace window**
 * ([EnrichmentEntity.orphanedSinceMs]) before permanent eviction,
 * covering transient absence (an unmounted volume, a mid-scan snapshot, a
 * revoked SAF grant awaiting resync) rather than treating every first-pass
 * miss as permanent loss.
 *
 * **Consent-independent.** Runs regardless of the enrichment
 * consent toggle — this is maintenance of ALREADY-authored state (no
 * network call, no decode), mirroring
 * [com.voxmachinaaudio.player.data.loudness.LoudnessAnchorReconciler]'s
 * own adjudication: a listener who has never enabled enrichment at
 * all still benefits from the store self-healing across a re-key.
 *
 * **Algorithm (mirrors [com.voxmachinaaudio.player.data.loudness.LoudnessAnchorReconciler.runReconcile]
 * exactly through the matching phase; diverges only at the terminal
 * disposition of an unmatched orphan):**
 * 1. Read every live song ([SongDao.loudnessAnchorScanRows] — the SAME
 *    live-song projection the loudness reconciler already
 *    reads; no second whole-`songs` projection). If empty,
 *    return — a transient empty snapshot must never drive an eviction pass
 *    (never destroy against an unpopulated library).
 * 1a. **[EnrichmentDao.clearOrphanedSinceForLiveRows].**
 *    Clears the orphan clock on EVERY row currently keyed to a live
 *    song, unconditionally — not just rows THIS pass remaps at step 4. A row
 *    can rejoin the live set via a path this reconciler never touches
 *    ([com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator.rebind]'s
 *    own re-key, or a same-`songId` resurrection that never left the live
 *    set), and none of those paths clear this reconciler's clock on their
 *    own. Without this step a stale clock from an earlier orphan episode
 *    would survive into the row's live identity and — because
 *    [EnrichmentDao.setOrphanedSince]'s guard preserves an already-non-null
 *    clock rather than restamping it — a LATER genuine re-orphan would carry
 *    the ancient clock straight into eviction with zero grace, destroying
 *    the backup blob. See that DAO method's own KDoc for the full account.
 * 2. Read every stored [EnrichmentEntity] row ([EnrichmentDao.allRows]) whose
 *    `songId` is not in the live set — the orphan candidates.
 * 2a. **PATH tier, AHEAD of the fingerprint cascade.**
 *    For every orphan
 *    carrying a non-null [EnrichmentEntity.canonicalLocation]/
 *    [EnrichmentEntity.fileName] (captured at backup-commit), look
 *    up the live song sharing that EXACT `(canonicalLocation, fileName)`
 *    pair — a `unique = true` index on `songs`, so at most one live song
 *    can ever match, and this tier needs NO reverse-ambiguity guard (unlike
 *    step 3 below). A hit → [EnrichmentDao.reanchorGuarded] to the live
 *    song's `songId` (same destination-collision precedence as step 3). This
 *    is what cures the rename case: an enrichment write's whole job is to
 *    RENAME the song, which permanently defeats [fingerprintOf] for exactly
 *    the rows this reconciler exists to protect — the file's PATH is the
 *    one thing that write never touches. An orphan with a NULL stored path
 *    (predates the path columns, or was already orphaned at the schema backfill),
 *    or whose path matches no live song (a genuinely MOVED file),
 *    falls through UNCHANGED to the fingerprint cascade below.
 * 3. Group the REMAINING orphans (those step 2a did not resolve) AND every
 *    live song by [fingerprintOf] (title/artist/duration).
 *    **Reverse-ambiguity guard, ported verbatim:** if MORE THAN
 *    ONE live song shares a fingerprint with an orphan pool, the WHOLE group
 *    stays orphaned this pass — never a guessed assignment. If exactly one
 *    live song shares it, run [LoudnessAnchor.resolve] (the same
 *    STRICT→METADATA_RETAG null-tolerant cascade the loudness reconciler
 *    uses) against that group's orphan candidates.
 *    - [LoudnessAnchor.MatchResult.Matched] → [EnrichmentDao.reanchorGuarded]
 *      (the per-row destination-existence-guarded
 *      transaction) to the live song's CURRENT
 *      `songId`. A destination collision (a concurrent writer's fresh row
 *      already at that id) leaves this orphan candidate stillOrphaned this
 *      pass rather than clobbering the concurrent row — same precedence law
 *      as the loudness reconciler. On a
 *      [LoudnessAnchor.MatchTier.METADATA_RETAG] match, the live song's
 *      CURRENT `fileSize` is also passed as [EnrichmentDao.reanchorGuarded]'s
 *      `refreshFileSize`, mirroring
 *      [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.remapOne]'s
 *      own tier-2 fileSize refresh — without it the row's stored anchor
 *      `fileSize` stays stale forever and the row can never again resolve at
 *      STRICT tier on a later pass.
 *    - [LoudnessAnchor.MatchResult.Dropped], or any sibling orphan in a
 *      matched group that was not the one actually matched → stillOrphaned.
 * 4. Every remapped-onto-a-live-id row has its orphan clock cleared
 *    ([EnrichmentDao.clearOrphanedSince]) — a fresh window if it is ever
 *    re-orphaned by a later churn event. Every stillOrphaned row has its
 *    clock STAMPED ([EnrichmentDao.setOrphanedSince] — a no-op if already
 *    set, preserving the original onset across repeated passes; the clock
 *    never restarts).
 * 5. **Eviction — replaces the loudness reconciler's `deleteByIds`
 *    ([EnrichmentDao.evictAgedOrphans]).** Runs on EVERY pass, even one with
 *    zero orphans this time — a previously-clocked orphan from an EARLIER
 *    pass may now have aged past the 5-day window and must still be swept.
 *    The query's own correlated `songId NOT IN (SELECT id FROM songs)` guard
 *    re-checks liveness at eviction time (not merely trusting the stored
 *    clock), so a row that was resurrected-but-not-yet-reclocked this exact
 *    pass is never wrongly evicted.
 *
 * **Idempotent.** A reconcile pass over an unchanged library (no orphans,
 * nothing aged past 5 days) resolves and evicts nothing — safe to re-run on
 * every scan completion indefinitely, per [start]'s subscription contract.
 */
open class EnrichmentAnchorReconciler(
    /**
     * The [com.voxmachinaaudio.player.data.LibrarySyncManager.scanGeneration]
     * flow extracted at the call site — the identical [StateFlow] both
     * [com.voxmachinaaudio.player.data.sanctum.SanctumReconciler] and
     * [com.voxmachinaaudio.player.data.loudness.LoudnessAnchorReconciler]
     * already subscribe to for the same scan-completion signal.
     */
    private val scanGeneration: StateFlow<Long>,
    private val songDao: SongDao,
    private val enrichmentDao: EnrichmentDao,
    /** Injectable clock — tests pin this to control the 5-day eviction
     *  window deterministically without a real wall-clock wait. */
    private val now: () -> Long = { System.currentTimeMillis() },
    /** Coroutine scope used by [start]. Defaults to a process-lifetime
     *  [SupervisorJob] + [Dispatchers.IO] scope, mirroring the two sibling
     *  reconcilers' own default exactly. Tests may inject an alternative
     *  scope. */
    private val reconcilerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {

    /**
     * Begins observing [scanGeneration]. Call once after construction.
     *
     * `.drop(1)` suppresses the [StateFlow]'s initial replay-value so the
     * reconciler's first real pass fires only after the first actual
     * scan-completion event post-subscription — identical discipline to
     * both sibling reconcilers' own [start] implementations.
     */
    fun start() {
        reconcilerScope.launch {
            scanGeneration
                .drop(1)
                .collect { runReconcile() }
        }
    }

    /**
     * Core reconcile pass — executed once per real scan-completion event.
     * `open` (mirrors the sibling reconcilers' own `open suspend fun
     * runReconcile`) so a test can subclass and override for a
     * subscription-discipline-only check without exercising the full
     * DB-backed algorithm.
     */
    internal open suspend fun runReconcile() {
        val liveSongs = songDao.loudnessAnchorScanRows()
        if (liveSongs.isEmpty()) {
            // A library not yet populated (or a transient empty snapshot)
            // means there is no live set to reconcile orphan candidates
            // against — and an empty snapshot must
            // never drive an eviction pass either. Skip the entire pass.
            return
        }
        // Enforce "a live row carries no
        // clock" directly, for EVERY re-attach path, not just this pass's own
        // remap below (step 4). A row that rejoined the live set via
        // TagWriteBackOrchestrator.rebind's re-key, or via a same-songId
        // resurrection that never left the live set at all, could otherwise
        // carry a stale clock from an EARLIER orphan episode into its live
        // identity — and a later genuine re-orphan would then no-op against
        // that stale non-null value ([EnrichmentDao.setOrphanedSince]'s own
        // "preserve original onset" guard) and be evicted with ZERO grace on
        // the very next pass, destroying the irreplaceable backup blob. See
        // [EnrichmentDao.clearOrphanedSinceForLiveRows]'s own KDoc for the
        // full defect account.
        enrichmentDao.clearOrphanedSinceForLiveRows()

        val liveIdSet = liveSongs.map { it.songId }.toHashSet()

        val allOrphans = enrichmentDao.allRows().filter { it.songId !in liveIdSet }

        // --- PATH tier, ahead of the fingerprint cascade ---
        // `(canonicalLocation, fileName)` is a UNIQUE index on `songs`
        // ("one row per physical file") — so, unlike the fingerprint
        // grouping below, at most one live song can ever share a given key.
        // This tier therefore needs NO reverse-ambiguity guard: a hit is
        // unconditionally correct. This is what cures the rename case —
        // an enrichment write's whole job is to RENAME the song, which
        // permanently defeats the fingerprint tier for exactly the rows
        // this reconciler exists to protect; the file's path is the one
        // thing that write never touches.
        val liveByPath = liveSongs.associateBy { it.canonicalLocation to it.fileName }

        val remappedNewIds = mutableListOf<Long>()
        val stillOrphanedOldIds = mutableListOf<Long>()
        val pathTierRemappedOrphanIds = mutableSetOf<Long>()

        for (orphan in allOrphans) {
            val canonicalLocation = orphan.canonicalLocation
            val fileName = orphan.fileName
            if (canonicalLocation == null || fileName == null) {
                // No stored path (a row predating the path columns, or already
                // orphaned at the `33→34` backfill) — falls through
                // UNCHANGED to the fingerprint cascade below.
                continue
            }
            val liveSong = liveByPath[canonicalLocation to fileName]
            if (liveSong == null) {
                // A genuinely MOVED file — no live song currently holds this
                // path. Falls through to the fingerprint cascade;
                // never guessed here.
                continue
            }
            // refreshFileSize intentionally omitted (null) here — a path-
            // anchored row no longer resolves via the fingerprint/format-
            // stamp cascade below, so refreshing its stored anchor fileSize
            // (the tier-2 METADATA_RETAG refresh the fingerprint tier applies
            // further down) buys this tier nothing.
            val applied = enrichmentDao.reanchorGuarded(orphan.songId, liveSong.songId)
            pathTierRemappedOrphanIds += orphan.songId
            if (applied) {
                remappedNewIds += liveSong.songId
            } else {
                // Same destination-collision precedence law as the
                // fingerprint tier below — a concurrent writer's fresh row
                // already occupies the destination; this orphan stays
                // orphaned rather than clobbering it.
                stillOrphanedOldIds += orphan.songId
            }
        }

        // Orphans the path tier already resolved (matched OR collided) are
        // excluded from the fingerprint cascade — the fallback below runs
        // over only the orphans the path tier left untouched (no stored path, or
        // a moved file it could not find).
        val orphans = allOrphans.filter { it.songId !in pathTierRemappedOrphanIds }

        val orphansByFingerprint = orphans.groupBy { it.fingerprint }
        val liveSongsByFingerprint = liveSongs.groupBy { song ->
            fingerprintOf(title = song.title, artist = song.artist, durationMs = song.durationMs)
        }

        for ((fingerprint, orphanCandidates) in orphansByFingerprint) {
            val liveSongsForFingerprint = liveSongsByFingerprint[fingerprint]
            if (liveSongsForFingerprint == null || liveSongsForFingerprint.size > 1) {
                // Zero live songs share this fingerprint (genuinely dead), or
                // MORE THAN ONE live song shares it (reverse-ambiguity —
                // never a wrong assignment). Either way the whole
                // group stays orphaned this pass.
                stillOrphanedOldIds += orphanCandidates.map { it.songId }
                continue
            }
            val liveSong = liveSongsForFingerprint[0]
            val liveStamp = LoudnessAnchor.Stamp(
                fingerprint = fingerprint,
                bitDepth = liveSong.bitDepth,
                sampleRate = liveSong.sampleRate,
                mimeType = liveSong.mimeType,
                fileSize = liveSong.fileSize,
            )
            val resolverCandidates = orphanCandidates.map { row ->
                LoudnessAnchor.Candidate(
                    songId = row.songId,
                    stamp = LoudnessAnchor.Stamp(
                        fingerprint = row.fingerprint,
                        bitDepth = row.bitDepth,
                        sampleRate = row.sampleRate,
                        mimeType = row.mimeType,
                        fileSize = row.fileSize,
                    ),
                )
            }
            when (val verdict = LoudnessAnchor.resolve(liveStamp, resolverCandidates)) {
                is LoudnessAnchor.MatchResult.Dropped -> {
                    stillOrphanedOldIds += orphanCandidates.map { it.songId }
                }
                is LoudnessAnchor.MatchResult.Matched -> {
                    // Any sibling candidate in this fingerprint group that
                    // was NOT the one actually matched stays orphaned.
                    for (candidate in orphanCandidates) {
                        if (candidate.songId != verdict.songId) {
                            stillOrphanedOldIds += candidate.songId
                        }
                    }
                    // Mirror the loudness
                    // precedent (LoudnessMeasurementDao.remapOne's own
                    // refreshFileSize) on a tier-2 (METADATA_RETAG) match:
                    // refresh the row's stored anchor fileSize to the live
                    // song's CURRENT value so it can return to STRICT-tier
                    // matching on a later pass, instead of staying stuck at
                    // tier-2 forever with a stale pre-retag fileSize.
                    val refreshFileSize = if (verdict.tier == LoudnessAnchor.MatchTier.METADATA_RETAG) {
                        liveSong.fileSize
                    } else {
                        null
                    }
                    val applied = enrichmentDao.reanchorGuarded(verdict.songId, liveSong.songId, refreshFileSize)
                    if (applied) {
                        remappedNewIds += liveSong.songId
                    } else {
                        // A concurrent writer's fresh row already occupies
                        // the destination — the stale orphan stays orphaned
                        // rather than clobbering the concurrent row (same
                        // precedence law as LoudnessAnchorReconciler).
                        stillOrphanedOldIds += verdict.songId
                    }
                }
            }
        }

        val atMs = now()
        remappedNewIds.forEach { enrichmentDao.clearOrphanedSince(it) }
        stillOrphanedOldIds.forEach { enrichmentDao.setOrphanedSince(it, atMs) }

        // Eviction runs on every pass (never gated behind orphans.isEmpty())
        // — a row clocked orphaned on an EARLIER pass may only now have aged
        // past the 5-day window; see class KDoc step 5.
        //
        // Deliberately WALL-CLOCK throughout (this [now] clock) —
        // NOT android.os.SystemClock.elapsedRealtime, even though
        // that would be the ordinary "monotonic clock" choice (as used in
        // EnrichmentHostRateLimiter). orphanedSinceMs
        // is PERSISTED in Room and must remain comparable across an app
        // restart/reboot; elapsedRealtime resets to (near) zero on reboot, so
        // switching the comparison clock alone while [EnrichmentEntity.orphanedSinceMs]
        // stays stamped in wall-clock milliseconds would silently compare two
        // DIFFERENT clock domains — every stored stamp would look either
        // infinitely old or negative-age against a just-rebooted elapsedRealtime reading.
        //
        // **Accepted risk.** A moderate FORWARD wall-clock
        // jump (a mis-set month, a "days" field fat-fingered as "months") on
        // an orphaned row can prematurely evict its irreplaceable backup —
        // plain wall-clock eviction cannot distinguish genuine 5-day age from
        // a forward jump of any magnitude. A `sanityFloorMs` ceiling on
        // [EnrichmentDao.evictAgedOrphans] would only catch apparent ages beyond an
        // ~400-day plausibility ceiling — a moderate jump still clears that
        // floor and evicts an honest row — so there is none. The clock-immune
        // alternative (rescan-count eviction rather than elapsed wall-clock time)
        // was declined in favor of this simpler 5-day form. See
        // [EnrichmentDao.evictAgedOrphans]'s own KDoc for the full account.
        enrichmentDao.evictAgedOrphans(atMs - FIVE_DAYS_MS)
    }

    private companion object {
        const val FIVE_DAYS_MS = 5L * 24 * 60 * 60 * 1000
    }
}
