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

package com.voxmachinaaudio.player.data.loudness.scan

import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.isDsdContent
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureDao
import com.voxmachinaaudio.player.data.loudness.MeasureEndReason
import com.voxmachinaaudio.player.data.loudness.TempoDecodeTap
import com.voxmachinaaudio.player.data.loudness.measurementRowFor
import com.voxmachinaaudio.player.data.saf.NullStorageVolumeProvider
import com.voxmachinaaudio.player.data.saf.StorageVolumeProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * Queue-domain work-stealing loudness scanner.
 *
 * Two workers fan out from the live playhead ([QueueOrderPublisher]) in
 * priority order N+1, N-1, N+2, N-2, ... (current track N queued last —
 * [QueueFanOut]), cache-first ([LoudnessMeasurementDao.findBySongId]
 * before any decode), single-flight-gated against the assay
 * ([LoudnessDecodeBroker]), governed by [ScanGovernor] admission (scan
 * producers never contend with the playback producer; safe-duck is
 * the correctness floor, this scanner is a strictly-additive optimization
 * layer that may die at any instant with zero consequence).
 *
 * **Re-anchor + skip-burst debounce.** The scanner subscribes to
 * [QueueOrderPublisher.queueOrder] but does not re-anchor on every emission
 * immediately — [SKIP_BURST_DEBOUNCE_MS] of stability is required first, so
 * a burst of rapid skips produces at most one re-anchor rather than one per
 * skip. Implemented via the [PrewarmController]-idiom generation guard
 * (reimplemented inline for the scanner; PrewarmController is not widened):
 * [anchorGeneration] increments on every observed
 * order change, and a worker mid-fan-out re-checks
 * `anchorGeneration.get() == capturedGeneration` at each slice boundary
 * (between tracks in its work list, not mid-decode — see [ProgressGate] for
 * the mid-decode rule).
 *
 * **Progress-gated cancellation ([ProgressGate]).** A worker partway
 * through decoding track T does not abort merely because the anchor moved —
 * [measureOne]'s `onProgress` callback re-checks [isStillInDomain] on every
 * decode slice and cancels only if T has left the domain (queue mutation
 * removed it, or the fan-out order no longer includes it after re-anchor)
 * AND its accumulated progress is below [PROGRESS_ABANDON_THRESHOLD]
 * ([ProgressGate.shouldAbandon]). Past that threshold, it runs to completion
 * (a completed measurement is permanent and never wasted) while a
 * sibling worker re-anchors immediately onto the fresh order.
 *
 * **Activation.** [ScannerController] is the sole entry point, exposing
 * [ScannerController.start]/[ScannerController.stop], and it is reached from production:
 * [LoudnessAcquisitionController]'s constructor builds `scanner` (this
 * class) and `scannerController` (`scanner.ScannerController(scope)`), and
 * [LoudnessAcquisitionController.start]/[LoudnessAcquisitionController.stop]
 * call `scannerController.start()`/`.stop()` — invoked from
 * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.bindService]'s
 * consent-gated `acquisitionEnabled` collector, a live listener
 * toggle. No unbidden/on-app-start activation is possible: it is enforced by that
 * consent gate.
 *
 * **`internal` visibility** (mirrors [LoudnessMeasurementDecoder]'s own
 * visibility — this constructor parameter list would
 * otherwise expose that `internal` type through a `public` signature, which
 * the Kotlin compiler itself rejects). No multi-module boundary separates
 * this package from [LoudnessMeasurementDecoder]'s or [SongDao]'s (single
 * `app` module, no `explicitApi` boundary), so `internal` here costs nothing.
 */
internal class QueueDomainScanner(
    private val queueOrderPublisher: QueueOrderPublisher,
    private val songDao: SongDao,
    private val loudnessDao: LoudnessMeasurementDao,
    private val decoderFactory: () -> LoudnessMeasurementDecoder,
    private val broker: LoudnessDecodeBroker,
    private val governorInputs: () -> ScanGovernor.ScanGovernorInputs,
    private val workerCount: () -> Int,
    /**
     * Failure ledger. [measureOne] reads the
     * row ONCE, after the single-flight claim and before the decode, so a songId
     * parked by [LoudnessScanFailureDao]
     * (a corrupt file can never become a recurring per-session
     * battery cost) is skipped by the SCANNER exactly as it is by
     * BACKFILL's own [com.voxmachinaaudio.player.data.db.SongDao.backfillCandidates]
     * query: an in-queue corrupt file must not re-enter the scanner's
     * fan-out and be re-decoded (and re-failed) on every single re-anchor.
     * A track still inside its retry backoff is skipped too, and a STALLED or
     * FAILED decode is charged (and a measured one cleared) through
     * [LoudnessFailureLedger], the same helper [BackfillWorker] uses.
     * Reuses [LoudnessScanFailureDao.findBySongId] — the SAME bounded,
     * indexed-by-primary-key read [BackfillWorker]'s own retry-parking call
     * site already performs, not a new query shape. Nullable/defaulted to
     * `null`: a `null` dao degenerates
     * to "never consult the ledger," never a crash.
     */
    private val failureDao: LoudnessScanFailureDao? = null,
    /**
     * The enrichment fingerprint tap's DAO. `null` (default) means "enrichment
     * not wired at this call site" — [measureOne] never constructs a
     * fingerprint tap. The
     * real production caller ([LoudnessAcquisitionController]) injects
     * [com.voxmachinaaudio.player.data.db.AppDatabase.pendingEnrichmentDao].
     * See [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintTapWiring]
     * for the shared gate+construct+record sequence this scanner and
     * [BackfillPass] both route through — factored once, not duplicated.
     */
    private val pendingEnrichmentDao: com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao? = null,
    /**
     * Local fingerprint-decode toggle, one-shot read per measure
     * attempt — mirrors [governorInputs]/[workerCount]'s own functional-DI
     * shape rather than threading a `Context` through this class. Defaults
     * to `{ false }` (never admits), matching [pendingEnrichmentDao]'s own
     * inert default. The real production caller supplies
     * [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.readEnrichmentEnabledOnce].
     */
    private val enrichmentEnabledProvider: suspend () -> Boolean = { false },
    /**
     * This scanner is Path B, the caller that bypassed
     * [com.voxmachinaaudio.player.data.enrichment.FingerprintCandidateDao]'s
     * SQL folder-exclusion filter entirely (Path A's own filter, unreachable
     * from here). Threaded into
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap]'s
     * own tap-level admission gate — the one choke point closing both paths.
     * `null` (default) means "exclusion set not wired at this call site," the
     * same inert-by-default shape [pendingEnrichmentDao] establishes; the
     * real production caller ([LoudnessAcquisitionController]) injects
     * [com.voxmachinaaudio.player.data.db.AppDatabase.excludedFingerprintFolderDao].
     */
    private val excludedFingerprintFolderDao: com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderDao? = null,
    /**
     * The volume witness. A track whose volume is absent is skipped, never
     * opened, and no charge site charges it ([LoudnessVolumeGuard]). The default [NullStorageVolumeProvider] resolves
     * nothing, so a construction site that supplies none charges as before (fail-open).
     */
    private val volumeProvider: StorageVolumeProvider = NullStorageVolumeProvider,
    /**
     * The persisted in-flight set written before each decode and cleared in
     * `finally` ([ScanAttemptMarkers]). The default marks nothing.
     */
    private val attemptMarkers: ScanAttemptMarkers = NoOpScanAttemptMarkers,
    /** Monotonic clock for the re-anchor debounce. Persisted stamps stay
     *  wall-clock ([LoudnessFailureLedger]). */
    private val elapsedRealtime: () -> Long = android.os.SystemClock::elapsedRealtime,
    /**
     * Whether a decode this scanner makes anyway also estimates tempo
     * ([com.voxmachinaaudio.player.data.loudness.isTempoMeasurementWanted]), read per measure attempt. It never
     * makes a track stale here.
     */
    private val tempoWantedProvider: suspend () -> Boolean = { false },
) {
    companion object {
        private const val TAG = "QueueDomainScanner"

        /** Producer-thread nice value for every scan decode — mirrors
         *  [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver]'s
         *  `ASSAY_THREAD_NICE`. Never negative — see
         *  [LoudnessMeasurementDecoder.measure]'s `producerPriority`
         *  contract, which has no default for exactly this reason. */
        const val SCAN_THREAD_NICE = 5

        /** Playhead-stability settle window before a fan-out re-anchor
         *  fires (~2-3 s, tuned constant). A burst of rapid skips
         *  inside this window collapses to at most one re-anchor. */
        const val SKIP_BURST_DEBOUNCE_MS = 2_500L

        /** Re-check cadence for [observeReanchor]'s debounce evaluation —
         *  see that function's KDoc for why a
         *  periodic re-poll, not emission-only observation, is required.
         *  Short relative to [SKIP_BURST_DEBOUNCE_MS] so the debounce
         *  window's elapse is observed promptly once it passes, without
         *  busy-polling. */
        const val REANCHOR_POLL_MS = 250L

        /** Progress fraction below which a domain-exit abandons an
         *  in-flight measurement outright (~50%). At or above this
         *  fraction the worker runs the decode to completion instead. */
        const val PROGRESS_ABANDON_THRESHOLD = 0.5f

        /** Re-evaluation cadence for the governor's admission verdict while
         *  a worker loop is idle/between tracks (this poll interval is
         *  the slice-boundary
         *  safety net so a governor state change is observed even absent a
         *  dedicated listener callback wired to this scanner). */
        const val GOVERNOR_POLL_MS = 5_000L
    }

    private val anchorGeneration = AtomicLong(0L)
    @Volatile private var latestOrder: QueueOrderSnapshot = QueueOrderSnapshot.EMPTY

    /**
     * Governor-halt wake signal (see [nudge]).
     *
     * **`extraBufferCapacity = 1` does NOT make every [nudge] delivery
     * durable.** `MutableSharedFlow`'s default `replay = 0` means the
     * buffer-and-replay-cache machinery only exists for currently-registered
     * collectors — with **zero active collectors** (the gap between a
     * worker's `withTimeoutOrNull(GOVERNOR_POLL_MS) { haltWakeSignal.first() }`
     * timing out/returning and the NEXT call re-entering that same
     * expression), `tryEmit`'s `nCollectors == 0` fast path drops the value
     * on the floor — there is no subscriber to buffer it FOR. The one-slot
     * buffer only helps a nudge that arrives while a worker IS already
     * suspended inside [nudge]'s consuming call (a second nudge in that
     * window is absorbed rather than requiring the collector to drain two).
     * **Net contract:** a nudge landing while a worker is genuinely
     * suspended in `first()` is delivered promptly; a nudge landing in the
     * narrow gap between poll iterations (no active collector) is dropped
     * and the halted worker simply falls back to its next ordinary
     * [GOVERNOR_POLL_MS] tick — never WORSE than poll-only
     * behavior, but not an unconditional "every nudge lands" guarantee.
     */
    private val haltWakeSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * Event-driven governor wake. A caller observing a
     * real state-change signal (the registered `PowerManager.OnThermalStatusChangedListener`)
     * calls this to interrupt a worker loop's [GOVERNOR_POLL_MS] halted-wait
     * early, so a thermal recovery (or any other externally-observed
     * governor-relevant event a future caller wants to nudge on) is acted on
     * promptly rather than waiting up to the full poll interval — **when the
     * timing lands right**; see [haltWakeSignal]'s own KDoc for the
     * best-effort (not guaranteed-delivery) contract this reduces to when no
     * worker is currently suspended awaiting a nudge. `tryEmit` is
     * idempotent and cheap regardless of outcome, never blocking, safe to
     * call from any thread (the production caller invokes it from a system
     * callback thread, not a coroutine).
     */
    fun nudge() {
        haltWakeSignal.tryEmit(Unit)
    }

    /** Set-backed membership mirror of [latestOrder].[QueueOrderSnapshot.playOrderSongIds]
     *  [isStillInDomain] is consulted on
     *  every decode progress slice (per-track, potentially many times per
     *  measurement), so an O(queue-length) `List.contains` scan on every
     *  such call is avoided. Built once per anchor commit (same
     *  cadence [latestOrder] itself is written — [observeReanchor]'s
     *  committed-snapshot branch), amortizing the O(n) `toHashSet()` cost
     *  across every progress-slice check between re-anchors rather than
     *  paying an O(n) scan on EACH check. */
    @Volatile private var latestOrderIds: Set<Long> = emptySet()

    /** Exposed `internal` (test seam): the live anchor's current generation,
     *  bumped once per committed re-anchor. */
    internal fun currentAnchorGeneration(): Long = anchorGeneration.get()

    /** Exposed `internal` (test seam): directly commit [snapshot] as the live
     *  anchor, bypassing [ReanchorDebouncer] — lets tests drive
     *  [currentWorkList] / [isStillInDomain] without waiting on the debounce
     *  window or spinning up [observeReanchor]'s collector coroutine. Not
     *  used by any production code path — [observeReanchor] is the only
     *  real caller of the anchor-commit logic, and it never calls this;
     *  it duplicates the commit shape inline instead (see that function). */
    internal fun forceAnchorForTest(snapshot: QueueOrderSnapshot) {
        latestOrder = snapshot
        latestOrderIds = snapshot.playOrderSongIds.toHashSet()
        anchorGeneration.incrementAndGet()
    }

    /**
     * Compute the current fan-out work list from [latestOrder], honoring
     * [QueueFanOut]'s priority + current-track-last ordering. Exposed
     * `internal` for direct unit-test drive without spinning up coroutines.
     */
    internal fun currentWorkList(): List<QueueFanOut.Position> =
        QueueFanOut.computeOrder(
            anchorIndex = latestOrder.currentDisplayIndex,
            size = latestOrder.playOrderSongIds.size,
        )

    /** Exposed `internal` (test seam) — see [isStillInDomain] KDoc; same
     *  function, just visible to tests under its private name's public
     *  twin. */
    internal fun isStillInDomainForTest(songId: Long): Boolean = isStillInDomain(songId)

    /**
     * Run one worker's loop: observe [queueOrderPublisher], debounce
     * re-anchors, drain [currentWorkList] with work-stealing (a
     * worker exhausting one direction naturally continues into whatever
     * entries remain — [QueueFanOut.computeOrder] already interleaves both
     * directions in priority order, so two workers draining the SAME list
     * from a shared cursor realize work-stealing without extra machinery;
     * see [WorkListCursor]).
     *
     * @param cursor Shared across all workers of one scanner instance — the
     *   work-stealing primitive. Each worker claims the next un-claimed
     *   position via [WorkListCursor.next]; when a worker's own claims run
     *   out because a sibling has raced ahead in the SAME direction bias,
     *   [WorkListCursor.next] simply hands it whatever position is next in
     *   the shared list — direction-agnostic stealing by construction.
     */
    private suspend fun workerLoop(cursor: WorkListCursor) {
        while (true) {
            val inputs = governorInputs()
            val verdict = ScanGovernor.decide(ScanWorkClass.QUEUE_SCAN, inputs)
            if (verdict is ScanGovernor.Verdict.Halt) {
                // Uniform ABANDON action — this loop holds no
                // in-flight decode between iterations of this outer while,
                // so "abandon" here is simply "do not start new work" and
                // wait for the next poll (or an earlier [nudge]). An in-flight
                // decode inside measureOne() observes governor state at its
                // own slice boundaries independently (see measureOne KDoc).
                withTimeoutOrNull(GOVERNOR_POLL_MS) { haltWakeSignal.first() }
                continue
            }

            val capturedGeneration = anchorGeneration.get()
            val position = cursor.next() ?: run {
                delay(GOVERNOR_POLL_MS)
                null
            } ?: continue

            if (anchorGeneration.get() != capturedGeneration) {
                // Re-anchored since this position was claimed — the cursor
                // itself will hand out fresh positions on its next call
                // (WorkListCursor rebuilds from currentWorkList() lazily);
                // simply skip acting on this stale claim.
                continue
            }

            val songIds = latestOrder.playOrderSongIds
            val songId = songIds.getOrNull(position.displayIndex) ?: continue

            measureOne(songId)
        }
    }

    /**
     * True if [songId] is still present in the CURRENT (live, possibly
     * re-anchored) play order — the domain-membership half of
     * [ProgressGate.shouldAbandon]. Reads [latestOrderIds] — a
     * [latestOrder]-mirroring `Set` rebuilt once per anchor commit
     * (this is called on every decode progress
     * slice, so the `Set` avoids an O(queue-length) `List.contains` scan per call) —
     * never the captured-generation work list a worker claimed
     * its position from. This is deliberately the LIVE domain, so a
     * re-anchor that already excludes [songId] is observed immediately
     * (domain = the CURRENT queue, not the queue as it was when the
     * decode started).
     */
    private fun isStillInDomain(songId: Long): Boolean =
        latestOrderIds.contains(songId)

    /**
     * Cache-first measure-one-track attempt (a songId lookup
     * precedes any decode; measured tracks cost one store read).
     *
     * The cache-first reads (the loudness row and, for a pre-decimator row,
     * the DSD song read) run BEFORE the claim, in their own guard: a throw
     * there is logged and skips the track uncharged (a CancellationException
     * is rethrown), and never ends the worker loop. Only a track that needs
     * measuring then takes the claim.
     *
     * Single-flight broker claim precedes any decode. A claim
     * failure (already claimed by a sibling worker, or an assay holds this
     * songId — assay supersedes speculation) is a silent skip, never an
     * error — another worker or a future re-anchor will retry it.
     *
     * **Progress-gated cancellation wiring.** The decoder's
     * `onProgress` callback re-checks [isStillInDomain] on every slice and
     * calls [LoudnessMeasurementDecoder.cancel] via [ProgressGate.shouldAbandon]
     * — a domain-exit below [PROGRESS_ABANDON_THRESHOLD] cancels; at or above
     * threshold (or while still in-domain) the decode is left alone to run
     * to completion, exactly mirroring [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver]'s
     * own `isSuperseded`-checked-inside-the-loop idiom (not shared —
     * that driver's supersession check is generation-based, not
     * progress-thresholded, so the shapes differ even though the callback
     * plumbing is the same).
     *
     * **Assay-supersession wiring.** [broker]'s [LoudnessDecodeBroker.tryClaimForScan]
     * `onSuperseded` callback is registered here as `decoder::cancel` — the
     * SAME cancellation entry point [ProgressGate] uses. If a Pressing Sheet
     * assay summons the same [songId] while this claim is held, the broker
     * invokes that callback synchronously from the assay's own call site
     * ([LoudnessDecodeBroker.assayStarted]), cancelling this in-flight
     * decode at its next slice boundary — no separate abandon code path,
     * no polling, no new invariant: an assay-superseded decode and a
     * domain-exit-abandoned decode are indistinguishable from the decoder's
     * point of view (both simply observe `cancelledFlag` and return null with
     * [LoudnessMeasurementDecoder.endReason] CANCELLED, per
     * [LoudnessMeasurementDecoder.measure]'s whole-file-only contract). A cancelled track is never marked failed or retry-parked: the
     * track simply returns to unmeasured and is re-derived on a later pass,
     * and in the assay-supersession case specifically, the assay's
     * own completed result will very likely harvest into the store anyway
     * (one-way `assay -> store`, [AssayHarvest]) — no coverage is
     * actually lost, only which path measured it.
     *
     * **Failure accounting.** A null result
     * whose [LoudnessMeasurementDecoder.endReason] is STALLED or FAILED (or
     * a null whose reason was never set, which is read as FAILED) is charged
     * once through [LoudnessFailureLedger.recordFailure], the same helper
     * [BackfillWorker] uses, so an unreadable or stalling file parks on the
     * existing threshold instead of being retried forever; a `measure` that
     * throws a non-cancellation exception is charged once too. CANCELLED
     * charges nothing, as does REJECTED (the bounded-call pool was full and no open or read was tried: no verdict on
     * the track), as does any failure whose track's volume is absent
     * ([LoudnessVolumeGuard]: the storage's fault, not the file's; checked again before the charge). A measured track
     * clears its prior streak
     * ([LoudnessScanFailureDao.clearOnSuccess]). The failure row is read once,
     * after the claim and before the decode, and a track that is parked or
     * still inside its retry backoff is skipped, as Backfill skips it. With
     * no [failureDao] the ledger is never consulted.
     */
    private suspend fun measureOne(songId: Long) {
        // Cache-first, by the one shared test LoudnessMeasurementEntity.needsRemeasure, with neither the low-band nor the tempo term:
        // a stored row is skipped unless its true peak is a sample peak (.carriesSamplePeak), or it is a DSD song's row
        // measured before the decimator cascade (.predatesDsdDecimator). Such a row is re-measured and overwritten in place by the upsert
        // below. A failed re-measure leaves it standing (every early return below keeps the row). DSD-ness is read
        // from the SONG, and only when the row predates the decimator cutoff; for such a row a non-DSD hit pays one
        // primary-key song read.
        // A row lacking only the low-band scalars is a third staleness that this scan does NOT act on
        // (remeasureLowBand = false): it is skipped here and left to Backfill (no foreground re-decode beside playback).
        // Per-track isolation: these two reads sit before the claim, so they carry their own guard. A DAO
        // throw is logged and skips the track uncharged; it never ends the worker loop.
        try {
            val existing = loudnessDao.findBySongId(songId)
            if (existing != null && !existing.needsRemeasure(remeasureLowBand = false, remeasureTempo = false) { songDao.findSongById(songId)?.isDsdContent() == true }) return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            VoxLog.e(TAG, "Scan cache-first read failed for songId=$songId: ${e.message}", e)
            return
        }
        // Parked-file admission and retry-backoff eligibility are checked
        // below, on the failure row read ONCE after the claim, so a concurrent charge costs at most a lost update,
        // never a double charge. A re-anchor must not re-decode (and re-fail) a file the ledger already gave up on.

        val decoder = decoderFactory()
        if (!broker.tryClaimForScan(songId, onSuperseded = decoder::cancel)) return
        try {
            val existingFailure = failureDao?.findBySongId(songId)
            if (existingFailure?.parked == true) return
            if (!LoudnessFailureLedger.isRetryEligible(existingFailure, System.currentTimeMillis())) return

            val song = songDao.findSongById(songId) ?: return
            // An absent volume: the open would fail for the storage's reason, not the file's. The track
            // is skipped, never opened, uncharged; the worker moves on. A provider that throws or resolves nothing is
            // not "absent" (fail-open), so such a row is charged as before.
            if (LoudnessVolumeGuard.isVolumeAbsent(song.canonicalLocation, volumeProvider)) return
            val tempoTap = if (tempoWantedProvider()) TempoDecodeTap(songId, song.mimeType) else null
            val result = try {
                // The attempt is marked before the decode and unmarked in finally: a file whose decode ends
                // the process is still marked at the next start.
                attemptMarkers.guarding(songId) {
                    com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintTapWiring
                        .measureWithOptionalFingerprintTap(
                            decoder = decoder,
                            songId = songId,
                            uriString = song.uri,
                            displayName = song.title,
                            requestMimeType = song.mimeType,
                            producerPriority = SCAN_THREAD_NICE,
                            requestCompressionType = song.compressionType,
                            durationMs = song.durationMs,
                            onProgress = { fraction ->
                                if (ProgressGate.shouldAbandon(isStillInDomain(songId), fraction)) {
                                    decoder.cancel()
                                }
                            },
                            pendingEnrichmentDao = pendingEnrichmentDao,
                            enrichmentEnabledProvider = enrichmentEnabledProvider,
                            canonicalLocation = song.canonicalLocation,
                            excludedFingerprintFolderDao = excludedFingerprintFolderDao,
                            tempoTap = tempoTap,
                        )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                VoxLog.e(TAG, "Scan decode threw for songId=$songId: ${e.message}", e)
                // Every charge site is gated by the volume: a throw while the volume is absent says nothing
                // about the file.
                if (failureDao != null && !LoudnessVolumeGuard.isVolumeAbsent(song.canonicalLocation, volumeProvider)) {
                    LoudnessFailureLedger.recordFailure(failureDao, songId, existingFailure?.failCount ?: 0)
                }
                return
            }

            if (result == null) {
                // CANCELLED charges nothing (domain exit, assay supersession, stop). STALLED and FAILED, and a null
                // whose reason was never set (a double that returns null without setting it, read as FAILED), are
                // charged once; the third charge parks under the existing threshold.
                // The charge is gated by the volume too: a STALLED or FAILED end while the volume is absent
                // is the storage's, not the file's. The STALLED outcome stands; only the charge is withheld.
                // REJECTED (the bounded-call pool was full, nothing was tried) is no verdict on the track either:
                // uncharged and skipped for this pass; the cache-first and eligibility checks bring it back on a later one.
                if (decoder.endReason != MeasureEndReason.CANCELLED && decoder.endReason != MeasureEndReason.REJECTED &&
                    failureDao != null &&
                    !LoudnessVolumeGuard.isVolumeAbsent(song.canonicalLocation, volumeProvider)
                ) {
                    LoudnessFailureLedger.recordFailure(failureDao, songId, existingFailure?.failCount ?: 0)
                }
                return
            }

            // Commit-time revalidation: re-read the live
            // song row and re-derive the anchor at commit, not decode-start,
            // so a retag/replace mid-decode is caught. Idempotent discard —
            // a mismatch simply skips the write; the file is re-measured on
            // a later pass (discard, re-measure later: idempotence
            // makes discard free).
            val liveSong = songDao.findSongById(songId) ?: return
            if (!anchorStillMatches(song, liveSong)) return

            // The one row-builder: the stamp is floored at the newest cutoff.
            loudnessDao.upsertPreserving(
                measurementRowFor(
                    song = liveSong,
                    integratedLufs = result.integratedLufs,
                    truePeakDbtp = result.truePeakDbtp,
                    provenance = LoudnessProvenance.SCANNED,
                    lowBand = result.lowBand,
                    tempo = tempoTap?.estimate(liveSong.durationMs),
                ),
            )
            // A measured track clears any prior failure streak, as Backfill does.
            failureDao?.clearOnSuccess(songId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            VoxLog.e(TAG, "Scan measurement failed for songId=$songId: ${e.message}", e)
        } finally {
            broker.releaseScanClaim(songId)
        }
    }

    /** Commit-time anchor revalidation — the five-column stamp must
     *  still agree between the row read at decode-start and the row read at
     *  commit-time. A plain field comparison; no [com.voxmachinaaudio.player.data.loudness.LoudnessAnchor]
     *  cascade is needed here (that resolver is for READ-time remap of a
     *  STALE songId across a rebuild — this is a same-songId, same-row
     *  liveness check across one decode's wall-clock duration). */
    private fun anchorStillMatches(decodeStart: SongEntity, atCommit: SongEntity): Boolean =
        decodeStart.title == atCommit.title &&
            decodeStart.artist == atCommit.artist &&
            decodeStart.durationMs == atCommit.durationMs &&
            decodeStart.bitDepth == atCommit.bitDepth &&
            decodeStart.sampleRate == atCommit.sampleRate &&
            decodeStart.mimeType == atCommit.mimeType &&
            decodeStart.fileSize == atCommit.fileSize

    /**
     * Debounced re-anchor observer — call once per [ScannerController]
     * lifetime from a dedicated coroutine. Bumps [anchorGeneration] only
     * after [QueueOrderPublisher.queueOrder] has been stable for
     * [SKIP_BURST_DEBOUNCE_MS] (skip-burst debounce), per
     * [ReanchorDebouncer]'s decision logic (tested in isolation —
     * this function is a thin coroutine shell over it).
     *
     * **Periodic re-check, not emission-only.**
     * [ReanchorDebouncer.observe] answers "has [debounceMs] elapsed since I
     * last saw a DIFFERENT snapshot" — that answer can flip from false to
     * true purely due to the PASSAGE OF TIME, with no new snapshot ever
     * arriving (the common case: the queue settles once and nothing
     * mutates it again for the rest of the session). A plain
     * `queueOrder.collect { ... }` only re-invokes its lambda when the
     * UPSTREAM [StateFlow] emits a NEW value — it does not re-poll on a
     * timer, so a queue that emits exactly once would never have its
     * debounce window's SUBSEQUENT elapse observed, and [latestOrder] would
     * stay [QueueOrderSnapshot.EMPTY] forever. This loop instead re-reads
     * [QueueOrderPublisher.queueOrder]'s CURRENT `.value` on a
     * [GOVERNOR_POLL_MS]-ish cadence ([REANCHOR_POLL_MS]) regardless of
     * whether a new emission has occurred — the debouncer itself is
     * unchanged (still only commits once truly stable), only the "when do I
     * ask" cadence changes, from "only when told" to "periodically, always."
     */
    private suspend fun observeReanchor() {
        val debouncer = ReanchorDebouncer(SKIP_BURST_DEBOUNCE_MS)
        while (true) {
            val snapshot = queueOrderPublisher.queueOrder.value
            val committed = debouncer.observe(snapshot, elapsedRealtime())
            if (committed != null) {
                latestOrder = committed
                latestOrderIds = committed.playOrderSongIds.toHashSet()
                anchorGeneration.incrementAndGet()
            }
            delay(REANCHOR_POLL_MS)
        }
    }

    /** Shared work-stealing cursor over one anchor generation's fan-out
     *  list — see [workerLoop] KDoc. Rebuilds lazily from
     *  [currentWorkList] whenever the generation it was built for goes
     *  stale, so a re-anchor is picked up by the very next [next] call
     *  across all workers without any explicit invalidation signal. */
    internal inner class WorkListCursor {
        private val cursorIndex = AtomicLong(0L)
        @Volatile private var builtForGeneration = -1L
        @Volatile private var list: List<QueueFanOut.Position> = emptyList()

        @Synchronized
        fun next(): QueueFanOut.Position? {
            val liveGeneration = anchorGeneration.get()
            if (builtForGeneration != liveGeneration) {
                list = currentWorkList()
                builtForGeneration = liveGeneration
                cursorIndex.set(0L)
            }
            val idx = cursorIndex.getAndIncrement()
            return list.getOrNull(idx.toInt())
        }
    }

    /**
     * Single entry point for lifecycle control — the ONLY public surface a
     * consent flow may call. Constructing a [QueueDomainScanner]
     * does nothing by itself; [ScannerController.start] is what launches
     * the observer + worker coroutines.
     */
    inner class ScannerController(private val scope: CoroutineScope) {
        private var job: Job? = null

        /**
         * Start the scanner: one re-anchor observer coroutine + [workerCount]
         * worker coroutines sharing one [WorkListCursor]. Idempotent — a
         * second call while already running is a no-op.
         *
         * **Dispatchers.IO hop.** The
         * production [scope] this class is launched on is
         * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.viewModelScope]
         * — `Main.immediate` by construction — and [measureOne]'s
         * [LoudnessMeasurementDecoder.measure] call is a fully blocking
         * decode (3-15s/track). A
         * bare `scope.launch { ... }` with no dispatcher argument inherits
         * the parent scope's `Main.immediate` context, so every worker loop
         * — and the blocking decode inside it — would run ON the main
         * thread: a guaranteed UI freeze/ANR. `launch` (not
         * `withContext`) here still launches CHILD coroutines of [job] under
         * [scope] — structured concurrency (cancellation propagation via
         * [stop]'s `job?.cancel()`) is unaffected by the dispatcher argument;
         * only the THREAD each child runs on changes. Mirrors the house
         * `scope.launch(Dispatchers.IO) { ... }` idiom already used for
         * blocking/IO-bound work launched off `viewModelScope` elsewhere
         * (e.g. [com.voxmachinaaudio.player.engine.PlaybackEngine]'s
         * `filePrepJob`, [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]'s
         * own numerous `viewModelScope.launch(Dispatchers.IO)` call sites) —
         * `Dispatchers.IO`, not `Dispatchers.Default`, matches that existing
         * convention for this exact shape (decode is I/O-plus-CPU, and the
         * codebase's standing idiom for "blocking work off Main" is IO, not
         * Default).
         */
        fun start() {
            if (job?.isActive == true) return
            val cursor = WorkListCursor()
            job = scope.launch(Dispatchers.IO) {
                launch { observeReanchor() }
                repeat(workerCount().coerceAtLeast(1)) {
                    launch { workerLoop(cursor) }
                }
            }
        }

        /** Stop the scanner — cancels the observer and all worker
         *  coroutines. State is derived, not latched, so no state needs
         *  saving: a subsequent [start] re-derives the anchor and work list
         *  from scratch. */
        fun stop() {
            job?.cancel()
            job = null
        }

        val isRunning: Boolean get() = job?.isActive == true
    }
}
