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

import android.content.Context
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer
import com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
import com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * App-foreground resume-SIGNAL, with three legs: the persistent
 * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner]
 * poll loop and the Discogs loop (the enrichment legs), and the loudness
 * Backfill re-kick.
 *
 * **The loop is the recovery mechanism, not this class.** Re-enqueuing
 * [EnrichmentFingerprintWorker]/[EnrichmentFetchWorker]'s own `WORK_NAME`
 * request on app-foreground would help only the narrow "listener re-opens the
 * app" moment — `ON_START` never fires while the listener is actively watching a
 * chain quietly die mid-session.
 * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner]
 * (a persistent `while (true)` poll loop, mirroring
 * [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner])
 * closes that gap structurally: it never depends on a `doWork` completion
 * reaching a rechain call in the first place, because there is no rechain —
 * only a poll.
 *
 * **Serves BOTH enrichment legs and a loudness leg.** The
 * observer ensures the AcoustID [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController]
 * loop AND the Discogs [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsAcquisitionController]
 * loop are each running (per their own independent consent toggles), and
 * re-kicks the loudness Backfill when measurement is enabled and none is running
 * — one observer, one install call, three legs, deliberately NOT a second
 * competing ProcessLifecycleOwner registration. See [kickIfEnabled].
 *
 * **The enrichment legs are a thin foreground SIGNAL, not a recovery mechanism.**
 * [ForegroundObserver.onStart] fires once per app-wide foreground transition
 * (via [androidx.lifecycle.ProcessLifecycleOwner], NOT per-`Activity`) and
 * simply (a) ensures the loop is running — [EnrichmentAcquisitionController.start]
 * is idempotent, a no-op if already running — and (b) [EnrichmentAcquisitionController.nudge]s
 * it, so a loop that happens to be mid-[EnrichmentScanner.GOVERNOR_POLL_MS]
 * wait re-checks admission promptly on resume rather than waiting out the
 * remainder of that poll window. The enrichment legs kick no WorkManager
 * request: the loops are their recovery mechanism. The loudness leg does kick
 * WorkManager: Backfill has no loop, so returning
 * to the app is what ends a retry wait (WorkManager's waits grow with each retry)
 * ([com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.rekickBackfillIfIdle]).
 *
 * **Consent reads are FRESH at signal time, never captured** — [ForegroundObserver.onStart]
 * reads [EnrichmentPreferenceStore.readEnrichmentEnabledOnce]/
 * [EnrichmentPreferenceStore.readEgressConsentEnabledOnce] (AcoustID leg),
 * [EnrichmentPreferenceStore.readDiscogsEgressConsentEnabledOnce] (Discogs leg) and
 * [LoudnessAcquisitionPreferenceStore.readAcquisitionEnabledOnce]/
 * [LoudnessAcquisitionPreferenceStore.readFullSpeedEnabledOnce] (loudness leg) on every
 * foreground transition, so a toggle flipped while backgrounded is honored
 * correctly on the very next resume — [EnrichmentAcquisitionController.start]
 * is only called when at least one is on; the loop's own two internal gates
 * ([com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintGate]/
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchAdmission])
 * independently re-read both toggles every iteration regardless.
 */
internal object EnrichmentForegroundResumeKick {
    private const val TAG = "EnrichmentForegroundResumeKick"

    /**
     * Pure decision extraction — mirrors [EnrichmentFingerprintWorker.shouldKickFetch]'s
     * own "no `Context`/`WorkManager`, directly unit-testable with plain
     * values" shape. The loop should be
     * ensured-running iff EITHER toggle is presently on — either alone is
     * enough to want it alive (the loop's own two halves independently ride
     * through whichever gate reads `false`, [EnrichmentScanner]'s own class
     * KDoc).
     */
    internal fun shouldEnsureRunning(enrichmentEnabled: Boolean, egressConsentEnabled: Boolean): Boolean =
        enrichmentEnabled || egressConsentEnabled

    /**
     * Fresh-read-then-signal — the real production body [ForegroundObserver.onStart]
     * delegates to. Reads the toggles fresh (never a stale captured flag,
     * class KDoc) and, iff [shouldEnsureRunning], ensures
     * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController]
     * is started (idempotent) and nudges it awake; then the Discogs leg; then the
     * loudness leg, which a throw in cannot affect the two enrichment legs.
     */
    internal suspend fun kickIfEnabled(context: Context) {
        val appContext = context.applicationContext

        val enrichmentEnabled = EnrichmentPreferenceStore.readEnrichmentEnabledOnce(appContext)
        val egressConsentEnabled = EnrichmentPreferenceStore.readEgressConsentEnabledOnce(appContext)
        if (shouldEnsureRunning(enrichmentEnabled, egressConsentEnabled)) {
            Log.i(TAG, "App-foreground resume-signal: ensuring EnrichmentScanner loop is running + nudging it awake")
            com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController.startAndNudge(appContext)
        }

        // The SAME foreground/startup ensure, extended to the Discogs leg's own poll
        // loop (independent toggle, independent driver). Deliberately ONE observer
        // serving every leg rather than a second competing ProcessLifecycle observer
        // + install call — "one thin trigger surface" (class KDoc). A process-death
        // that dropped the loop is re-armed on the very next foreground transition,
        // exactly as the AcoustID leg is. The loop's own consent gate re-reads consent
        // every iteration regardless.
        val discogsEgressConsentEnabled = EnrichmentPreferenceStore.readDiscogsEgressConsentEnabledOnce(appContext)
        if (discogsEgressConsentEnabled) {
            Log.i(TAG, "App-foreground resume-signal: ensuring DiscogsScanner loop is running + nudging it awake")
            com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsAcquisitionController.startAndNudge(appContext)
        }

        // The loudness leg: returning to the app
        // takes up a Backfill that stopped on heat or an examination and is waiting
        // (a retry wait). Consent and the full-speed
        // mode are read fresh. The decision (consent, then a fail-closed,
        // time-bounded running-read) is rekickBackfillIfIdle's alone.
        // A throw here is logged and cannot reach the enrichment legs above.
        try {
            val acquisitionEnabled = LoudnessAcquisitionPreferenceStore.readAcquisitionEnabledOnce(appContext)
            val fullSpeed = LoudnessAcquisitionPreferenceStore.readFullSpeedEnabledOnce(appContext)
            val rekicked = BackfillWorkerInitializer.rekickBackfillIfIdle(appContext, fullSpeed, acquisitionEnabled)
            if (rekicked) Log.i(TAG, "App-foreground resume-signal: no Backfill pass was running; re-kicked it")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "App-foreground loudness re-kick failed: ${e.message}", e)
        }
    }

    /** Dedicated app-scoped [CoroutineScope] the observer launches onto —
     *  mirrors [com.voxmachinaaudio.player.data.scan.FirstCriticalPhase.scope]'s
     *  own `SupervisorJob() + Dispatchers.IO` shape (a fresh preference read
     *  plus a WorkManager enqueue call, off the main thread, independent of
     *  any single caller's own lifecycle). */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * [androidx.lifecycle.DefaultLifecycleObserver] registered ONCE against
     * [androidx.lifecycle.ProcessLifecycleOwner]'s app-wide lifecycle
     * (class KDoc) — [onStart] fires on every foreground transition of the
     * WHOLE APPLICATION, not per-`Activity`.
     */
    internal object ForegroundObserver : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            scope.launch { kickIfEnabled(applicationContextRef ?: return@launch) }
        }
    }

    /** Set once by [install] — [ForegroundObserver] itself is a singleton
     *  `object` (registered exactly once, [install]'s own KDoc) and has no
     *  `Context` of its own to close over, so the application context is
     *  captured here at install time instead of threaded through
     *  [androidx.lifecycle.Lifecycle.addObserver]'s fixed
     *  [DefaultLifecycleObserver] signature. */
    private var applicationContextRef: Context? = null

    /**
     * Register [ForegroundObserver] against
     * [androidx.lifecycle.ProcessLifecycleOwner]'s lifecycle — call exactly
     * ONCE, from the app's single main-process startup point
     * ([com.voxmachinaaudio.player.VoxMachinaApplication.onCreate], guarded there
     * against the `:tagworker` secondary-process `Application.onCreate()`
     * re-entry that class's own KDoc documents). A second [install] call
     * would register a duplicate observer — [androidx.lifecycle.Lifecycle.addObserver]
     * has no de-dup of its own — so this is deliberately NOT idempotent;
     * callers must not call it more than once.
     */
    internal fun install(context: Context) {
        applicationContextRef = context.applicationContext
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(ForegroundObserver)
    }
}
