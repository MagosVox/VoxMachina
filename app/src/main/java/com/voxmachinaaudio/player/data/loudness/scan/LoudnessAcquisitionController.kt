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

import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.work.ExistingPeriodicWorkPolicy
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The activation-wiring assembly for Loudness Normalization acquisition.
 *
 * **This class is the consent-gated caller of acquisition — never unbidden.** Every mechanism this class assembles
 * ([QueueDomainScanner], [LoudnessDecodeBroker.shared], [ScanGovernor],
 * [BackfillWorkerInitializer]) has no other production
 * caller. [start]/[stop] are the
 * sole entry points, invoked from [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.bindService]
 * gated on [com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore.acquisitionEnabled]'s
 * live value (never on app start unconditionally).
 *
 * **Shared broker (load-bearing requirement).** [broker]
 * defaults to [LoudnessDecodeBroker.shared] — THE process-wide instance
 * [BackfillWorker] already injects (that class's own KDoc: an activation
 * site assembling QueueDomainScanner/ScannerController MUST
 * inject THIS SAME shared instance, not a fresh LoudnessDecodeBroker()).
 * No two concurrent decodes of one file, across scanner, backfill,
 * and assay, is unenforceable otherwise.
 *
 * **Governor thermal listener registration (event-driven).**
 * [PowerManager.addThermalStatusListener] (API 29+)
 * is registered here — the ONE call site in this codebase that does so.
 * Below API 29 (no listener
 * API), [AndroidScanGovernorInputs]'s own poll-fallback (its class KDoc: "poll
 * fallback (OEM-variance hedge)") is the sole thermal-freshness mechanism —
 * the listener here is purely a promptness optimization (the scanner's
 * worker loop already re-polls the governor every [QueueDomainScanner.GOVERNOR_POLL_MS]
 * regardless), never a correctness requirement.
 *
 * **QUEUE_SCAN is covenant-path-scoped.**
 * [QueueOrderPublisher] is built from [diagnostics] —
 * [com.voxmachinaaudio.player.engine.PlaybackEngine.playbackDiagnostics] —
 * whose `queue` field is populated ONLY for USB/covenant queue-mode sessions
 * (that publisher's own KDoc). This class does NOT
 * extend emission into the Heretical fork's `PlaybackService` `request*`
 * methods. A
 * Heretical session simply sees an empty/stale [QueueOrderSnapshot] and the
 * scanner's fan-out list degenerates to empty; Heretical listeners still
 * converge via BACKFILL + tag-bootstrap + safe-duck, disclosed structurally
 * via the coverage witness, never silently.
 *
 * **sessionActive / isInteractive producers.**
 * [governorInputs] reads [engineSessionActive] (the SAME [StateFlow] this
 * class also feeds into [EngineSessionLivenessWitness] via
 * [com.voxmachinaaudio.player.service.PlaybackService.onCreate] — no
 * second parallel flag) and a fresh [AndroidScanGovernorInputs] poll for
 * every other input, including the `isInteractive` field.
 */
public class LoudnessAcquisitionController(
    private val appContext: Context,
    private val diagnostics: StateFlow<PlaybackDiagnostics>,
    private val engineSessionActive: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val broker: LoudnessDecodeBroker = LoudnessDecodeBroker.shared,
    /**
     * The full-speed toggle's live state. A collector on this flow (started in [start], cancelled in
     * [stop]) re-enqueues BACKFILL's WorkManager registration with relaxed
     * (full-speed) or strict (ordinary) constraints on every flip — see
     * [BackfillWorkerInitializer]'s own "Full-speed constraint relaxation"
     * KDoc section for why this re-enqueue is necessary (WorkManager does
     * not retroactively relax a constraint set already registered).
     * Defaults to a StateFlow that never emits `true`, so a caller that
     * omits this parameter gets the strict-only behavior.
     */
    private val fullSpeedEnabled: StateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(false),
) {
    private companion object {
        const val TAG = "LoudnessAcquisitionController"
    }

    private val governorShell = AndroidScanGovernorInputs(appContext)
    private val queueOrderPublisher = QueueOrderPublisher(diagnostics, scope)

    /**
     * Full-speed note: QUEUE_SCAN has no charging requirement in
     * [ScanGovernor.decide]'s ladder even at `fullSpeed = false` (that
     * method's own KDoc: "QUEUE_SCAN has no charging requirement") — the
     * full-speed toggle's meaningful relaxation is therefore BACKFILL's
     * charging requirement, not QUEUE_SCAN's (which was never gated on it).
     * [governorInputs] below always calls [ScanGovernor.decide] with
     * `fullSpeed`'s default (`false`) for exactly this reason — QUEUE_SCAN's
     * own admission is unaffected either way; [BackfillWorker.doWork] is the
     * real full-speed consultation site (reads
     * [com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore.fullSpeedEnabled]
     * independently, since BACKFILL runs on its own WorkManager-scheduled
     * process boundary with no shared reference to this controller).
     */
    private fun governorInputs(): ScanGovernor.ScanGovernorInputs =
        governorShell.snapshot(
            sessionActive = engineSessionActive.value,
            assayInFlight = broker.assayInFlight,
        )

    private val scanner = QueueDomainScanner(
        queueOrderPublisher = queueOrderPublisher,
        songDao = AppDatabase.getInstance(appContext).songDao(),
        loudnessDao = AppDatabase.getInstance(appContext).loudnessMeasurementDao(),
        decoderFactory = { LoudnessMeasurementDecoder(appContext) },
        broker = broker,
        governorInputs = ::governorInputs,
        workerCount = { ScanGovernor.decide(ScanWorkClass.QUEUE_SCAN, governorInputs()).let { verdict ->
            (verdict as? ScanGovernor.Verdict.Admitted)?.workerCeiling ?: 1
        } },
        // Parked-file admission check, same failure ledger BACKFILL already consults.
        failureDao = AppDatabase.getInstance(appContext).loudnessScanFailureDao(),
        // The REAL wiring site: the fingerprint tap rides this scanner's
        // own decoder.measure(...) call whenever the toggle admits it.
        // Dormant in the field while enrichmentEnabled holds its
        // default-off value (EnrichmentFingerprintTapWiring's own KDoc).
        pendingEnrichmentDao = AppDatabase.getInstance(appContext).pendingEnrichmentDao(),
        enrichmentEnabledProvider = {
            com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
                .readEnrichmentEnabledOnce(appContext)
        },
        // This scanner is the Path B call site the folder-exclusion SQL filter
        // never reached; wiring the live DAO here closes it at the shared
        // tap-level admission gate instead.
        excludedFingerprintFolderDao = AppDatabase.getInstance(appContext).excludedFingerprintFolderDao(),
        // An absent volume never charges; an attempt is marked before it
        // decodes, so a file that ends the process is counted at the next start.
        volumeProvider = com.voxmachinaaudio.player.data.saf.AndroidStorageVolumeProvider(appContext),
        attemptMarkers = SharedPrefsScanAttemptMarkers.of(appContext),
        tempoWantedProvider = { com.voxmachinaaudio.player.data.loudness.isTempoMeasurementWanted(appContext) },
    )

    private val scannerController = scanner.ScannerController(scope)

    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null

    /** Job handle for the [fullSpeedEnabled] collector — started in [start],
     *  cancelled in [stop] (cancel-prior-job discipline, same shape every
     *  other guarded collector in this codebase uses). */
    private var fullSpeedCollectorJob: Job? = null

    /**
     * Read-only listener-vocabulary acquisition status (see
     * [LoudnessAcquisitionStatus] KDoc). Derives LIVE from
     * a fresh [governorInputs] read against [ScanGovernor.decide]'s real
     * QUEUE_SCAN verdict — the same admission ladder the scanner's own
     * worker loop consults, never a re-derived/parallel judgment. Called
     * on-demand (e.g. from a UI poll) — this is a plain synchronous
     * function, not a `StateFlow`, mirroring [governorInputs]'s own
     * "safe to call from any thread" pass-through contract.
     */
    public fun currentStatus(): LoudnessAcquisitionStatus =
        LoudnessAcquisitionStatus.fromVerdict(ScanGovernor.decide(ScanWorkClass.QUEUE_SCAN, governorInputs()))

    /**
     * Start acquisition — consent-gated call site's affirmative action.
     * Idempotent: [QueueDomainScanner.ScannerController.start] is itself
     * idempotent (a second call while already running is a no-op, that
     * method's own KDoc); the [fullSpeedEnabled] collector job is cancelled
     * before relaunch too (cancel-prior-job discipline), so a repeated
     * [start] call never accumulates a second collector.
     *
     * Registers the thermal listener (API 29+; class KDoc) and starts the
     * queue-domain scanner (the scanner is live the
     * instant acquisition is enabled, so it can anchor onto whatever queue
     * is already playing), schedules the BACKFILL periodic work at its
     * CURRENT full-speed preference value, and launches the collector that
     * re-enqueues on every subsequent flip.
     */
    public fun start() {
        registerThermalListener()
        scannerController.start()
        BackfillWorkerInitializer.scheduleBackfill(appContext, fullSpeed = fullSpeedEnabled.value)

        // A PeriodicWorkRequest does not run at enqueue time — WorkManager's
        // first tick lands ~11-12h out (scheduleBackfill's own PERIOD_HOURS).
        // Without a prompt kick, a listener enabling measurement (or a
        // 500-track library on full-speed) would sit at 0% coverage for
        // hours, since only the queue scanner (anchored on the playing
        // queue, not the library at large) makes any progress in that
        // window. kickBackfillNow fires ONE prompt, fullSpeed-aware one-shot
        // pass immediately; the scheduleBackfill call above remains the
        // long-term convergence guarantee regardless.
        BackfillWorkerInitializer.kickBackfillNow(appContext, fullSpeed = fullSpeedEnabled.value)

        fullSpeedCollectorJob?.cancel()
        fullSpeedCollectorJob = scope.launch {
            var prev = fullSpeedEnabled.value
            fullSpeedEnabled.collect { enabled ->
                if (enabled != prev) {
                    // REPLACE, never KEEP — see BackfillWorkerInitializer's
                    // own KDoc: a KEEP-policy call would leave the PRIOR
                    // constraint set registered, since WorkManager does not
                    // diff constraints on a duplicate unique-work
                    // registration under KEEP.
                    BackfillWorkerInitializer.scheduleBackfill(
                        appContext,
                        fullSpeed = enabled,
                        existingWorkPolicy = ExistingPeriodicWorkPolicy.REPLACE,
                    )
                    // Flipping full-speed ON should begin an
                    // unconstrained pass immediately, not wait for the next
                    // periodic window (up to 12h away). Never kicked on the
                    // OFF flip — turning full-speed off is a politeness
                    // relaxation, not an enable event, and needs no prompt
                    // pass of its own.
                    if (enabled) {
                        BackfillWorkerInitializer.kickBackfillNow(appContext, fullSpeed = true)
                    }
                }
                prev = enabled
            }
        }
    }

    /**
     * Stop acquisition. No state is saved (derived, not latched): a subsequent [start]
     * re-derives the scanner's anchor and the BACKFILL work list from
     * scratch. Coverage FREEZES (disabling acquisition after
     * measurement freezes coverage but leaves leveling running on store +
     * tag-bootstrap + safe-duck) — this method only stops ACQUISITION;
     * [com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS]
     * application is an independent switch (after consent, the switches are
     * independent), never touched here.
     *
     * **[BackfillWorkerInitializer.cancelBackfill] also cancels a pending
     * kick/continuation.** A [BackfillWorkerInitializer.kickBackfillNow]
     * or self-rechain continuation left enqueued past this call would
     * otherwise still run one more BACKFILL pass after disable — coverage
     * freezing on stop is this method's own documented contract, so
     * [BackfillWorkerInitializer.cancelBackfill] cancels
     * [BackfillWorkerInitializer.WORK_NAME] AND BOTH rotating continuation
     * slots ([BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A]/
     * [BackfillWorkerInitializer.CONTINUATION_WORK_NAME_B]) now, not just the
     * periodic anchor.
     */
    public fun stop() {
        scannerController.stop()
        BackfillWorkerInitializer.cancelBackfill(appContext)
        unregisterThermalListener()
        fullSpeedCollectorJob?.cancel()
        fullSpeedCollectorJob = null
    }

    public val isRunning: Boolean get() = scannerController.isRunning

    /**
     * Register [PowerManager.addThermalStatusListener] (API 29+ / Q) —
     * event-driven re-evaluation.
     *
     * **Real nudge, not a bare log.** The listener calls
     * [QueueDomainScanner.nudge] — a cheap, non-blocking, BEST-EFFORT wake
     * signal (see [QueueDomainScanner.nudge]'s own KDoc:
     * delivery is not guaranteed when no worker is
     * currently suspended awaiting one) that, WHEN the timing lands, lets a
     * halted QUEUE_SCAN worker observe a thermal state CHANGE within one
     * scheduler tick instead of waiting up to the full
     * [QueueDomainScanner.GOVERNOR_POLL_MS] interval. A dropped nudge is
     * never worse than poll-only behavior — the worker simply
     * falls back to its next ordinary poll tick. [governorInputs] is still
     * re-read fresh on every call regardless of whether this listener fired
     * OR whether a fired nudge was actually delivered (poll-based
     * [AndroidScanGovernorInputs.snapshot] remains the actual data source;
     * the listener only shortens HOW LONG a halted worker waits before its
     * next fresh read, on a best-effort basis, and never substitutes for
     * that read).
     */
    private fun registerThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (thermalListener != null) return
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            android.util.Log.d(TAG, "Thermal status changed: $status — nudging scanner for a prompt governor re-check")
            scanner.nudge()
        }
        try {
            pm.addThermalStatusListener(listener)
            thermalListener = listener
        } catch (e: Exception) {
            VoxLog.e(TAG, "Thermal listener registration failed (non-fatal — poll fallback still covers this): ${e.message}", e)
        }
    }

    private fun unregisterThermalListener() {
        val listener = thermalListener ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        try {
            pm.removeThermalStatusListener(listener)
        } catch (e: Exception) {
            VoxLog.e(TAG, "Thermal listener removal failed: ${e.message}", e)
        } finally {
            thermalListener = null
        }
    }
}
