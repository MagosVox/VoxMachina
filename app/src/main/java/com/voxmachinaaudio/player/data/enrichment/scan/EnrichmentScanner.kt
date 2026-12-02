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

package com.voxmachinaaudio.player.data.enrichment.scan

import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.enrichment.EnrichmentArtCache
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateDao
import com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchAdmission
import com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass
import com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintGate
import com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintPass
import com.voxmachinaaudio.player.data.enrichment.FingerprintCandidateDao
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient
import com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient
import com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import com.voxmachinaaudio.player.data.loudness.scan.ScanWorkClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Persistent-loop enrichment driver.
 *
 * **Faithful mirror of [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner] —
 * a `while (true)` poll loop, not a fragile WorkManager self-rechain chain
 * that can be Doze-evicted between `doWork`
 * completing and its own re-enqueue call.** Two per-work-class loops
 * ([fingerprintLoop]/[fetchLoop], one per [ScanWorkClass.ENRICHMENT_FINGERPRINT]/
 * [ScanWorkClass.ENRICHMENT_FETCH] — the loudness scanner has only ONE work
 * class, so this is two SIBLING copies of the identical shape, not a
 * structural divergence) each:
 *
 * - On [ScanGovernor.Verdict.Halt] (device-state gate) OR the local
 *   admission gate reading `false` — mirrors
 *   [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner.workerLoop]'s
 *   own `Verdict.Halt` branch EXACTLY: `withTimeoutOrNull(GOVERNOR_POLL_MS) {
 *   wakeSignal.first() }` then `continue` — RIDES THROUGH, never returns,
 *   never lets the loop's own coroutine complete. A [nudge] (consent flip,
 *   app-foreground, a fresh fingerprint row) wakes it early; absent one, the
 *   next [GOVERNOR_POLL_MS] tick re-checks from scratch.
 * - On [ScanGovernor.Verdict.Admitted] with the local gate reading `true` —
 *   runs exactly ONE bounded pass of the existing, unmodified batch-drain
 *   logic ([EnrichmentFingerprintPass.run] / [EnrichmentFetchPass.run] — the
 *   SAME bounded, wall-clock-time-boxed, per-row-governor-rechecking passes
 *   [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintWorker]/
 *   [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker]
 *   already drive — this class adds a NEW caller of that same logic, it does
 *   not duplicate it), then `delay(GOVERNOR_POLL_MS)` and loops again.
 *
 * **Admission gates REUSED, never re-derived** ([EnrichmentFingerprintGate.isFingerprintDecodeAdmitted]/
 * [EnrichmentFetchAdmission.isFetchAdmitted]) — the exact named derivation
 * points [EnrichmentFingerprintPass]/[EnrichmentFetchPass] themselves
 * consult, so this loop's own admission reading can never drift from the
 * pass's own gate.
 *
 * **Single-flight against the WorkManager periodic backstop
 * ([EnrichmentPassSingleFlight]).** Both [fingerprintLoop] and [fetchLoop]
 * run their pass call through [singleFlight] — the SAME guard
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker.doWork]/
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintWorker.doWork]
 * ALSO wrap their own `run()` calls through, so this loop and the periodic
 * WorkManager anchor can never both drive the SAME pass concurrently — see
 * [EnrichmentPassSingleFlight]'s own class KDoc for the full rationale.
 *
 * **Producer -> consumer nudge (no separate WorkManager kick).**
 * [fingerprintLoop] calls [nudgeFetch] whenever
 * a pass processes at least one candidate — mirrors
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintWorker.shouldKickFetch]'s
 * own rationale ("a freshly-fingerprinted row would sit unpicked... with no
 * wake"), but as an in-process wake of the ALREADY-RUNNING fetch loop rather
 * than a fresh WorkManager enqueue.
 *
 * **Lifecycle** — [ScannerController.start]/[ScannerController.stop], the
 * SAME single-entry-point shape as
 * [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner.ScannerController].
 * Driven by [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController] —
 * see that class's own KDoc for the toggle-gated start/stop wiring, mirroring
 * [com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionController].
 */
internal class EnrichmentScanner(
    private val pendingEnrichmentDao: PendingEnrichmentDao,
    private val fingerprintCandidateDao: FingerprintCandidateDao,
    /** Threaded through unchanged to [EnrichmentFingerprintPass.run]'s own
     *  tap-level folder-exclusion admission backstop. */
    private val excludedFingerprintFolderDao: com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderDao? = null,
    private val loudnessDao: LoudnessMeasurementDao,
    private val songDao: SongDao,
    private val candidateDao: EnrichmentCandidateDao,
    private val broker: LoudnessDecodeBroker,
    private val decoderFactory: () -> LoudnessMeasurementDecoder,
    private val acoustIdClient: AcoustIdApiClient,
    private val musicBrainzClient: MusicBrainzApiClient,
    private val coverArtClient: CoverArtArchiveClient,
    private val artCache: EnrichmentArtCache,
    private val governorInputs: () -> ScanGovernor.ScanGovernorInputs,
    /** Local fingerprint-compute toggle — one-shot read per loop
     *  iteration, reused (never re-derived) via [EnrichmentFingerprintGate]. */
    private val enrichmentEnabledProvider: suspend () -> Boolean,
    /** Network-egress consent — one-shot read per loop iteration,
     *  reused (never re-derived) via [EnrichmentFetchAdmission]. */
    private val egressConsentProvider: suspend () -> Boolean,
    /** Loudness-bonus consent — threaded through unchanged to
     *  [EnrichmentFingerprintPass.run] (that parameter's own KDoc). */
    private val loudnessAcquisitionEnabledProvider: suspend () -> Boolean,
    private val singleFlight: EnrichmentPassSingleFlight = EnrichmentPassSingleFlight,
    /** Re-evaluation cadence — [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner.GOVERNOR_POLL_MS]'s
     *  own default (5s), overridable for tests so a halt/admit cycle does not
     *  require a real multi-second wait to observe. */
    private val governorPollMs: Long = GOVERNOR_POLL_MS,
) {
    companion object {
        private const val TAG = "EnrichmentScanner"

        /** Mirrors [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner.GOVERNOR_POLL_MS]
         *  exactly — same re-evaluation cadence, same rationale (slice-
         *  boundary safety net between event-driven [nudge] wakes). */
        const val GOVERNOR_POLL_MS = 5_000L
    }

    private val fingerprintWakeSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val fetchWakeSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * Admission fast-path watermark. In-memory only, NEVER persisted
     * (derive-don't-latch — a process restart re-derives from an honest first
     * scan, starting ARMED below). Scoped to [fingerprintLoop] ONLY —
     * [FingerprintCandidateDao.fingerprintCandidates]'s
     * own non-sargable `LOWER(mimeType)`/`TRIM(compressionType)` predicate
     * (that DAO's own class KDoc) is the whole-`songs`-table admission scan
     * this watermark exists to stop re-running every tick; [fetchLoop]'s own
     * per-stage `findByStage` queries are indexed-by-stage lookups over the
     * much smaller `pending_enrichment` table, not the cost this targets, so
     * [fetchLoop] carries no watermark of its own.
     *
     * `true` ("armed") means the NEXT [fingerprintLoop] iteration should call
     * [EnrichmentFingerprintPass.run]; `false` ("disarmed") skips the call
     * entirely, going straight to the SAME `withTimeoutOrNull(pollMs){
     * wake.first() }; continue` wait branch the governor-Halt/enrichment-disabled
     * branch above already uses. Safe to skip the WHOLE pass here — unlike
     * [DiscogsFetchPass] (see [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsScanner.admissionWatermarkArmed]'s
     * own KDoc for why that sibling can only skip its admission SUB-step),
     * [EnrichmentFingerprintPass] carries no separate backoff-bearing backlog
     * table of its own: [FingerprintCandidateDao.fingerprintCandidates] IS
     * its entire work source, and it is a plain `WHERE pe.songId IS NULL`
     * predicate with no retry/backoff state to strand — a contested
     * (broker-claim-lost) candidate is simply reoffered by the very next call
     * to the same query, never converted to a row this watermark could ever
     * hide.
     *
     * Starts `true` — [fingerprintLoop]'s FIRST iteration after
     * [ScannerController.start] always runs a real, honest scan; disarming
     * happens only after a pass's own [EnrichmentFingerprintPass.PassResult.candidateCount]
     * reads `0` — a genuine DB-row-existence fact (that field's own KDoc),
     * not an eligibility-filtered heuristic.
     */
    private val fingerprintAdmissionWatermarkArmed = java.util.concurrent.atomic.AtomicBoolean(true)

    /**
     * **Nudge-generation guard — closes the lost-wake race on the
     * admission-ENABLED post-pass write.** Mirrors
     * [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsScanner.admissionRearmGeneration]
     * exactly: a [nudgeFingerprint] landing WHILE a [fingerprintLoop] pass is
     * in flight (after that pass's own `fingerprintCandidates()` snapshot,
     * before the post-pass watermark write below) would be clobbered — the
     * pass found nothing, so the post-pass write would do an unconditional
     * `set(false)`, silently disarming the very re-arm the nudge had just
     * announced. Incremented in [nudgeFingerprint] alongside `set(true)`; the
     * loop snapshots this generation at tick start and only lets the
     * post-pass write disarm the watermark if no nudge raced in between. In-
     * memory only, never persisted.
     */
    private val fingerprintRearmGeneration = java.util.concurrent.atomic.AtomicLong(0)

    /** Wake ONLY the fingerprint loop early — mirrors
     *  [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner.nudge]'s
     *  best-effort (not guaranteed-delivery, see that method's own KDoc)
     *  contract exactly: a nudge landing while the loop is genuinely
     *  suspended in `first()` is delivered promptly; one landing in the
     *  narrow inter-iteration gap is dropped and the loop simply falls back
     *  to its next ordinary [governorPollMs] tick.
     *
     *  **ALSO re-arms [fingerprintAdmissionWatermarkArmed].** Every
     *  caller (consent-flip, restart, rescope, foreground-resume, and the
     *  [com.voxmachinaaudio.player.data.LibrarySyncManager] library-
     *  mutation seam) is, by definition, a moment the `songs`
     *  table may have just grown a fresh fingerprint candidate — the ONE
     *  signal this watermark cannot derive on its own once disarmed.
     *
     *  **The real race here is the admission-ENABLED post-pass
     *  write in [fingerprintLoop] clobbering a nudge that landed mid-pass** —
     *  not any inter-iteration wake-signal gap. [fingerprintRearmGeneration]
     *  (bumped below) closes that race FULLY: the loop refuses to
     *  disarm on a nothing-found tick if a nudge's generation postdates that
     *  tick's own start.
     *
     *  **Increment-before-set ordering (mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsScanner.nudge]
     *  exactly).** The generation bump runs BEFORE the watermark `set(true)`
     *  below, not after. With the reverse order, a [fingerprintLoop] post-pass
     *  read landing in the gap between `set(true)` and the increment would
     *  observe the OLD generation (matching `rearmGenAtTickStart`) and take
     *  the "no nudge raced" disarm branch — silently dropping the
     *  just-announced re-arm the instant after it was set. Incrementing first
     *  means any post-pass read landing anywhere from that point onward
     *  already sees the advanced generation and takes the "leave armed"
     *  branch, closing the window completely. */
    fun nudgeFingerprint() {
        fingerprintRearmGeneration.incrementAndGet()
        fingerprintAdmissionWatermarkArmed.set(true)
        fingerprintWakeSignal.tryEmit(Unit)
    }

    /** Wake ONLY the fetch loop early — same best-effort contract as
     *  [nudgeFingerprint]. */
    fun nudgeFetch() {
        fetchWakeSignal.tryEmit(Unit)
    }

    /** Wake BOTH loops — the app-foreground / consent-flip trigger point
     *  ([EnrichmentAcquisitionController]'s own call site). */
    fun nudge() {
        nudgeFingerprint()
        nudgeFetch()
    }

    /**
     * ENRICHMENT_FINGERPRINT loop — see class KDoc. `internal` (not
     * `private`) purely so the composition test suite can drive one loop in
     * isolation without spinning up [fetchLoop] alongside it.
     */
    internal suspend fun fingerprintLoop() {
        while (true) {
            try {
                val enrichmentEnabled = enrichmentEnabledProvider()
                val verdict = ScanGovernor.decide(ScanWorkClass.ENRICHMENT_FINGERPRINT, governorInputs())
                if (!shouldRun(EnrichmentFingerprintGate.isFingerprintDecodeAdmitted(enrichmentEnabled), verdict)) {
                    // Uniform ABANDON (ScanGovernor's own class KDoc) — RIDE
                    // THROUGH, never return from this loop. Mirrors
                    // QueueDomainScanner.workerLoop's own Halt branch exactly.
                    withTimeoutOrNull(governorPollMs) { fingerprintWakeSignal.first() }
                    continue
                }

                // Admission fast-path. A disarmed watermark means
                // the MOST RECENT real scan found zero fingerprint candidates
                // (a genuine DB-row-existence fact, [fingerprintAdmissionWatermarkArmed]'s
                // own KDoc) — skip re-running EnrichmentFingerprintPass.run
                // entirely this tick and ride the SAME wait branch the
                // governor-Halt/enrichment-disabled checks above already use.
                if (!fingerprintAdmissionWatermarkArmed.get()) {
                    withTimeoutOrNull(governorPollMs) { fingerprintWakeSignal.first() }
                    continue
                }

                // Nudge-generation guard snapshot (see
                // [fingerprintRearmGeneration]'s own KDoc) — taken before the
                // pass below runs, so the post-pass write can detect a nudge
                // that raced the pass.
                val rearmGenAtTickStart = fingerprintRearmGeneration.get()
                val result = singleFlight.runFingerprintExclusive {
                    EnrichmentFingerprintPass.run(
                        fingerprintCandidateDao = fingerprintCandidateDao,
                        pendingEnrichmentDao = pendingEnrichmentDao,
                        excludedFingerprintFolderDao = excludedFingerprintFolderDao,
                        loudnessDao = loudnessDao,
                        broker = broker,
                        decoderFactory = decoderFactory,
                        governorInputs = governorInputs,
                        enrichmentEnabledProvider = enrichmentEnabledProvider,
                        loudnessAcquisitionEnabledProvider = loudnessAcquisitionEnabledProvider,
                    )
                }
                if (result != null) {
                    // Re-derive the watermark from THIS pass's own
                    // fresh query count (a `null` result means
                    // EnrichmentPassSingleFlight contention — the WorkManager
                    // backstop already holds the slot — so this tick observed
                    // nothing; leave the watermark untouched rather than
                    // judging on no data).
                    if (result.candidateCount > 0) {
                        fingerprintAdmissionWatermarkArmed.set(true)
                    } else if (fingerprintRearmGeneration.get() == rearmGenAtTickStart) {
                        // Nudge-generation guard — no [nudgeFingerprint]
                        // landed during this pass, so this nothing-found
                        // verdict is honest and safe to disarm on.
                        fingerprintAdmissionWatermarkArmed.set(false)
                    }
                    // else: a nudge raced this pass (generation advanced
                    // since rearmGenAtTickStart) — leave the watermark ARMED
                    // rather than clobbering the re-arm the nudge announced
                    // (the lost-wake race this guard closes).
                }
                // Producer -> consumer nudge (class KDoc) — a freshly-fingerprinted
                // row should not sit idle for up to governorPollMs before the
                // ALREADY-RUNNING fetch loop notices it.
                if (result != null && result.processedCount > 0) {
                    nudgeFetch()
                }

                delay(governorPollMs)
            } catch (e: CancellationException) {
                // stop() cancels this loop's Job — this MUST propagate or the
                // loop becomes un-stoppable. Rethrow ahead of the blanket
                // catch below (the codebase's established
                // CancellationException-first idiom).
                throw e
            } catch (e: Exception) {
                // Blanket per-iteration containment — the property that makes
                // QueueDomainScanner.measureOne's loop unkillable (its own
                // try/catch(Exception), QueueDomainScanner.kt:425), applied
                // here at the loop's per-iteration granularity. The mirror
                // copied workerLoop's SHAPE but measureOne owns the catch that
                // makes the shape load-bearing; without this, an uncaught
                // DAO/governor/provider throw terminates this loop — and, since
                // both loops share one non-supervisor Job (ScannerController),
                // takes the sibling fetch loop down with it. Log + back off one
                // poll interval so a hard-failing pass cannot hot-spin.
                VoxLog.e(TAG, "fingerprint loop iteration failed — riding through: ${e.message}", e)
                delay(governorPollMs)
            }
        }
    }

    /**
     * ENRICHMENT_FETCH loop — see class KDoc. `internal` for the same test
     * seam reason as [fingerprintLoop].
     */
    internal suspend fun fetchLoop() {
        while (true) {
            try {
                val egressConsentEnabled = egressConsentProvider()
                val verdict = ScanGovernor.decide(ScanWorkClass.ENRICHMENT_FETCH, governorInputs())
                if (!shouldRun(EnrichmentFetchAdmission.isFetchAdmitted(egressConsentEnabled), verdict)) {
                    withTimeoutOrNull(governorPollMs) { fetchWakeSignal.first() }
                    continue
                }

                singleFlight.runFetchExclusive {
                    EnrichmentFetchPass.run(
                        pendingEnrichmentDao = pendingEnrichmentDao,
                        songDao = songDao,
                        acoustIdClient = acoustIdClient,
                        musicBrainzClient = musicBrainzClient,
                        coverArtClient = coverArtClient,
                        artCache = artCache,
                        egressConsentEnabled = egressConsentEnabled,
                        candidateDao = candidateDao,
                        governorInputs = governorInputs,
                    )
                }

                delay(governorPollMs)
            } catch (e: CancellationException) {
                // See fingerprintLoop's identical branch — stop() must be able
                // to cancel this loop.
                throw e
            } catch (e: Exception) {
                // Blanket per-iteration containment — see fingerprintLoop's
                // identical branch for the full rationale (mirror of
                // QueueDomainScanner.measureOne's own catch, the property this
                // loop's stuck-proofness actually rests on).
                VoxLog.e(TAG, "fetch loop iteration failed — riding through: ${e.message}", e)
                delay(governorPollMs)
            }
        }
    }

    /**
     * Single entry point for lifecycle control — mirrors
     * [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner.ScannerController]'s
     * shape exactly, including the `Dispatchers.IO` hop (that class's own
     * KDoc documents the hazard — the SAME hazard applies
     * here: a bare `scope.launch` inherits the caller's dispatcher, and this
     * loop's passes perform blocking decode/network I/O).
     */
    inner class ScannerController(private val scope: CoroutineScope) {
        private var job: Job? = null

        /** Start both loops. Idempotent — a second call while already
         *  running is a no-op, mirrors [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner.ScannerController.start]. */
        fun start() {
            if (job?.isActive == true) return
            job = scope.launch(Dispatchers.IO) {
                launch { fingerprintLoop() }
                launch { fetchLoop() }
            }
        }

        /** Stop both loops. No state to save (derived, not latched —
         *  a subsequent [start] re-derives everything from scratch). */
        fun stop() {
            job?.cancel()
            job = null
        }

        val isRunning: Boolean get() = job?.isActive == true
    }
}

/** True iff this loop iteration should run its bounded pass — the local
 *  admission gate reads `true` AND the governor did not halt. Extracted as a
 *  plain top-level function (no `Context`, no suspension) so the "Halt does
 *  NOT terminate, Admitted DOES run" branch is directly unit-testable with
 *  plain values — a "pure decision extraction" idiom used throughout the
 *  enrichment surface. */
internal fun shouldRun(locallyAdmitted: Boolean, verdict: ScanGovernor.Verdict): Boolean =
    locallyAdmitted && verdict !is ScanGovernor.Verdict.Halt
