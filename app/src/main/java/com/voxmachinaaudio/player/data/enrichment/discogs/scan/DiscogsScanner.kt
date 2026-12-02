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

package com.voxmachinaaudio.player.data.enrichment.discogs.scan

import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchAdmission
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsAdmissionCandidateDao
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateDao
import com.voxmachinaaudio.player.data.enrichment.discogs.PendingDiscogsEnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchPass
import com.voxmachinaaudio.player.data.enrichment.network.DiscogsApiClient
import com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentPassSingleFlight
import com.voxmachinaaudio.player.data.enrichment.scan.shouldRun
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
 * Persistent-loop Discogs enrichment driver.
 *
 * **The structural cure for "Restart / add-a-folder does not auto-start the
 * Discogs scan."** A [DiscogsFetchWorker] WorkManager
 * job + a 24 h periodic backstop alone has no live driver — a wedged
 * (`ExistingWorkPolicy.KEEP`, Doze-evicted) WorkSpec would strand freshly-admitted
 * rows until the next 24 h tick. This class gives the Discogs leg the SAME
 * never-sleeping `while (true)` poll loop the AcoustID leg already has, making
 * the wedge class **structurally unreachable**: the loop re-derives
 * its work list every [GOVERNOR_POLL_MS] tick regardless of any WorkManager
 * state.
 *
 * **Faithful mirror of
 * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner] —
 * but a SINGLE loop, not two.** The AcoustID scanner carries two per-work-class
 * loops (`fingerprintLoop` for the local decode/upload stage, `fetchLoop` for
 * the network lookup). The Discogs pipeline has **no local fingerprint stage**
 * — it queries Discogs by a song's existing tags — so only the fetch half
 * exists here. Every other property is preserved verbatim:
 *
 * - **Rides through** [ScanGovernor.Verdict.Halt] (device posture) and a
 *   consent-`false` reading via `withTimeoutOrNull(pollMs){ wake.first() };
 *   continue` — never returns, never lets its coroutine complete,
 *   mirroring [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner.fetchLoop].
 * - **Reuses `ScanWorkClass.ENRICHMENT_FETCH`** — device/thermal/
 *   battery posture is process-wide, not per-source; per-host rate discipline
 *   stays with `EnrichmentHostRateLimiter.Host.DISCOGS`, unchanged. Identical
 *   choice [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchWorker]
 *   itself already makes.
 * - **Default-DENY preserved** — [discogsEgressConsentProvider] is
 *   re-read every iteration through the SAME
 *   [EnrichmentFetchAdmission.isFetchAdmitted] derivation the AcoustID fetch
 *   loop consults (a pure `= egressConsentEnabled` gate); nothing egresses and
 *   `pending_discogs_enrichment` is untouched until the Discogs egress toggle
 *   is explicitly on.
 * - **Single-flight against the WorkManager periodic backstop** —
 *   the pass runs through [EnrichmentPassSingleFlight.runDiscogsFetchExclusive],
 *   the SAME slot [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchWorker.doWork]
 *   wraps its own `run()` through, so this loop and the periodic anchor can
 *   never double-drive the same pass / double-spend the same `Host.DISCOGS`
 *   rate budget.
 * - **Per-iteration blanket containment** — [CancellationException]
 *   rethrown first (so [ScannerController.stop] can cancel the loop), then a
 *   blanket `catch (Exception)` + one-poll back-off so a hard-failing pass
 *   cannot kill the loop or hot-spin. Mirrors
 *   [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner.fetchLoop]'s
 *   own load-bearing catch.
 *
 * **Lifecycle** — [ScannerController.start]/[ScannerController.stop], the same
 * single-entry-point shape as [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner.ScannerController],
 * driven by [DiscogsAcquisitionController].
 */
internal class DiscogsScanner(
    private val pendingDiscogsEnrichmentDao: PendingDiscogsEnrichmentDao,
    private val discogsCandidateDao: DiscogsCandidateDao,
    private val discogsAdmissionCandidateDao: DiscogsAdmissionCandidateDao,
    private val songDao: SongDao,
    private val discogsClient: DiscogsApiClient,
    private val governorInputs: () -> ScanGovernor.ScanGovernorInputs,
    /** Network-egress consent — one-shot read per loop iteration,
     *  reused (never re-derived) via [EnrichmentFetchAdmission]. */
    private val discogsEgressConsentProvider: suspend () -> Boolean,
    /** The real transactional runner for [DiscogsFetchPass]'s own per-row
     *  delete+recordReAdmission — the app-scoped controller supplies
     *  `db.withTransaction { }`, mirroring
     *  [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchWorker.doWork]'s
     *  own `transactionRunner` wiring. */
    private val transactionRunner: suspend (suspend () -> Unit) -> Unit,
    private val singleFlight: EnrichmentPassSingleFlight = EnrichmentPassSingleFlight,
    /** Re-evaluation cadence — mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner.GOVERNOR_POLL_MS]
     *  (5 s), overridable for tests so a halt/admit cycle needs no real wait. */
    private val governorPollMs: Long = GOVERNOR_POLL_MS,
) {
    companion object {
        private const val TAG = "DiscogsScanner"

        /** Mirrors
         *  [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner.GOVERNOR_POLL_MS]
         *  exactly — same re-evaluation cadence, same slice-boundary rationale. */
        const val GOVERNOR_POLL_MS = 5_000L
    }

    private val fetchWakeSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * **Admission fast-path watermark.**
     * In-memory only, NEVER persisted (derive-don't-latch — a
     * process restart re-derives from an honest first scan, starting ARMED
     * below). `true` ("armed") means the NEXT [fetchLoop] iteration should
     * call [DiscogsFetchPass.run] with its own `admissionScanEnabled = true`
     * (run the non-sargable `songs`-table admission scan,
     * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsAdmissionCandidateDao]'s
     * own class KDoc); `false` ("disarmed") skips ONLY that admission scan —
     * [DiscogsFetchPass.run]'s own `admissionScanEnabled` KDoc is the
     * authoritative statement of why the SEARCH/RESOLVE stage walks
     * are never gated by this flag.
     *
     * Starts `true` — [fetchLoop]'s FIRST iteration after [ScannerController.start]
     * always runs a real, honest admission scan; disarming happens only after
     * a pass THAT ACTUALLY RAN admission reports nothing to find (below).
     */
    private val admissionWatermarkArmed = java.util.concurrent.atomic.AtomicBoolean(true)

    /**
     * **Nudge-generation guard — closes the
     * lost-wake race on the admission-ENABLED post-pass write.** A [nudge]
     * landing WHILE an admission-enabled [fetchLoop] pass is in flight (after
     * that pass's own DB snapshot, before the post-pass watermark write
     * below) must not be clobbered: if the pass found nothing, an
     * unconditional `set(false)` would silently disarm the very
     * re-arm the nudge had just announced — the freshly-inserted row the
     * nudge was for would then sit unwitnessed until the 12/24 h WorkManager
     * backstop or an unrelated later nudge.
     *
     * Incremented in [nudge] alongside `set(true)`; the loop snapshots this
     * generation at tick start and only lets the post-pass write disarm the
     * watermark if no nudge raced in between (see [fetchLoop]'s own
     * `rearmGenAtTickStart` comment). In-memory only, never persisted — same
     * derive-don't-latch posture as [admissionWatermarkArmed] itself.
     */
    private val admissionRearmGeneration = java.util.concurrent.atomic.AtomicLong(0)

    /** Wake the fetch loop early — the consent-flip / restart / rescope /
     *  app-foreground trigger point. Best-effort (not guaranteed-delivery):
     *  a nudge landing while the loop is suspended in `first()` is delivered
     *  promptly; one landing in the narrow inter-iteration gap is dropped and
     *  the loop falls back to its next [governorPollMs] tick. Mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner.nudgeFetch].
     *
     *  **ALSO re-arms [admissionWatermarkArmed].** Every nudge
     *  caller (consent-flip, restart, rescope, foreground-resume, and the
     *  [com.voxmachinaaudio.player.data.LibrarySyncManager] library-
     *  mutation seam) is, by definition, a moment the `songs`
     *  table may have just grown a fresh admission candidate — the ONE signal
     *  this watermark cannot derive on its own once disarmed.
     *
     *  **The race to guard is the admission-ENABLED post-pass
     *  write in [fetchLoop] clobbering a nudge that landed mid-pass** — NOT
     *  the admission-DISABLED skip branch, which can only ever
     *  `set(true)` and so can never lose a re-arm. [admissionRearmGeneration]
     *  (bumped below) closes that race FULLY: the loop refuses to disarm
     *  on a nothing-found enabled tick if a nudge's generation postdates that
     *  tick's own start.
     *
     *  **Increment-before-set ordering.** The generation
     *  bump runs BEFORE the watermark `set(true)` below, not after. With the
     *  reverse order, a [fetchLoop] post-pass read landing in the gap between
     *  `set(true)` and the increment would observe the OLD generation
     *  (matching `rearmGenAtTickStart`) and take the "no nudge raced" disarm
     *  branch — silently dropping the just-announced re-arm the instant after
     *  it was set. Incrementing first means any post-pass read landing
     *  anywhere from that point onward already sees the advanced generation
     *  and takes the "leave armed" branch, closing the window completely; the
     *  loop cannot observe a state where the generation is stale but the
     *  watermark is already armed. */
    fun nudge() {
        admissionRearmGeneration.incrementAndGet()
        admissionWatermarkArmed.set(true)
        fetchWakeSignal.tryEmit(Unit)
    }

    /**
     * ENRICHMENT_FETCH loop for the Discogs pipeline — `internal` purely so
     * the composition test suite can drive it in isolation, mirroring
     * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner.fetchLoop]'s
     * own test seam.
     */
    internal suspend fun fetchLoop() {
        while (true) {
            try {
                val egressConsentEnabled = discogsEgressConsentProvider()
                val verdict = ScanGovernor.decide(ScanWorkClass.ENRICHMENT_FETCH, governorInputs())
                if (!shouldRun(EnrichmentFetchAdmission.isFetchAdmitted(egressConsentEnabled), verdict)) {
                    withTimeoutOrNull(governorPollMs) { fetchWakeSignal.first() }
                    continue
                }

                // Read ONCE per tick; this tick's own pass call and
                // its post-pass watermark update below must agree on what
                // was actually asked for (see [nudge]'s own KDoc for the
                // narrow race this snapshot-then-write shape accepts).
                val admissionScanEnabledThisTick = admissionWatermarkArmed.get()
                // Nudge-generation guard snapshot (see
                // [admissionRearmGeneration]'s own KDoc) — taken alongside the
                // admission-enabled read above so both reflect the SAME tick
                // start, before the pass below runs.
                val rearmGenAtTickStart = admissionRearmGeneration.get()
                val result = singleFlight.runDiscogsFetchExclusive {
                    DiscogsFetchPass.run(
                        pendingDiscogsEnrichmentDao = pendingDiscogsEnrichmentDao,
                        candidateDao = discogsCandidateDao,
                        songDao = songDao,
                        admissionCandidateDao = discogsAdmissionCandidateDao,
                        discogsClient = discogsClient,
                        discogsEgressConsentEnabled = egressConsentEnabled,
                        governorInputs = governorInputs,
                        transactionRunner = transactionRunner,
                        admissionScanEnabled = admissionScanEnabledThisTick,
                    )
                }
                // Re-derive the watermark from THIS tick's own
                // fresh result (a `null` result means EnrichmentPassSingleFlight
                // contention — the WorkManager backstop already holds the
                // slot — so this tick observed nothing; leave the watermark
                // untouched rather than judging on no data).
                if (result != null) {
                    if (admissionScanEnabledThisTick) {
                        // A genuine admission judgment was made this tick —
                        // the watermark may legitimately DISARM here.
                        // [DiscogsFetchPass.PassResult.anyStageRowsObserved]'s
                        // own KDoc is the authoritative DB-row-existence
                        // argument for why this is safe.
                        val shouldArm = result.admittedThisPass > 0 || result.anyStageRowsObserved
                        if (shouldArm) {
                            admissionWatermarkArmed.set(true)
                        } else if (admissionRearmGeneration.get() == rearmGenAtTickStart) {
                            // Nudge-generation guard — no [nudge] landed
                            // during this pass, so this nothing-found verdict
                            // is honest and safe to disarm on.
                            admissionWatermarkArmed.set(false)
                        }
                        // else: a nudge raced this pass (generation advanced
                        // since rearmGenAtTickStart) — leave the watermark
                        // ARMED rather than clobbering the re-arm the nudge
                        // announced (the lost-wake race this guard closes).
                    } else if (result.anyStageRowsObserved) {
                        // Admission was skipped this tick, but the
                        // UNCONDITIONAL stage walks alone discovered real DB
                        // rows (e.g. a staleness re-admission) — self-heal
                        // REARM without waiting for an explicit nudge. Never
                        // DISARM from a skipped-admission tick — no admission
                        // judgment was made, so there is nothing to disarm on.
                        admissionWatermarkArmed.set(true)
                    }
                }

                delay(governorPollMs)
            } catch (e: CancellationException) {
                // stop() cancels this loop's Job — MUST propagate or the loop
                // becomes un-stoppable. Rethrow ahead of the blanket catch
                // (the codebase's CancellationException-first idiom).
                throw e
            } catch (e: Exception) {
                // Blanket per-iteration containment — see
                // EnrichmentScanner.fetchLoop's identical branch for the full
                // rationale. Without this, an uncaught DAO/governor/provider
                // throw terminates the loop and resurrects the very
                // "gets stuck, had to re-toggle" defect this class exists to
                // cure. Log + back off one poll interval so a hard-failing
                // pass cannot hot-spin.
                VoxLog.e(TAG, "discogs fetch loop iteration failed — riding through: ${e.message}", e)
                delay(governorPollMs)
            }
        }
    }

    /**
     * Single entry point for lifecycle control — mirrors
     * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner.ScannerController]
     * exactly, including the `Dispatchers.IO` hop (this loop's pass performs
     * blocking network I/O; a bare `scope.launch` would inherit the caller's
     * dispatcher).
     */
    inner class ScannerController(private val scope: CoroutineScope) {
        private var job: Job? = null

        /** Start the loop. Idempotent — a second call while already running
         *  is a no-op. */
        fun start() {
            if (job?.isActive == true) return
            // Single loop — no nested `launch` wrapper (the AcoustID sibling
            // wraps two child loops in one parent job; Discogs has only the
            // fetch loop, so the parent job IS the loop). `job.cancel()` in
            // [stop] cancels it directly.
            job = scope.launch(Dispatchers.IO) { fetchLoop() }
        }

        /** Stop the loop. No state to save — a subsequent [start] re-derives
         *  everything from scratch. */
        fun stop() {
            job?.cancel()
            job = null
        }

        val isRunning: Boolean get() = job?.isActive == true
    }
}
