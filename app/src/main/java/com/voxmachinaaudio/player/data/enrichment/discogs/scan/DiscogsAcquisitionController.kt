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

import android.content.Context
import androidx.room.withTransaction
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.enrichment.network.DiscogsApiClient
import com.voxmachinaaudio.player.data.loudness.scan.AndroidScanGovernorInputs
import com.voxmachinaaudio.player.data.loudness.scan.EngineSessionLivenessWitness
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The activation-wiring assembly for the Discogs enrichment poll loop.
 *
 * **Faithful mirror of
 * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController]** —
 * a singleton `object` with its OWN app-lifetime [CoroutineScope]
 * (`SupervisorJob() + Dispatchers.IO`), assembling [DiscogsScanner] from real
 * production dependencies and owning
 * [DiscogsScanner.ScannerController.start]/[DiscogsScanner.ScannerController.stop]/[DiscogsScanner.nudge]
 * as its sole entry points. See that sibling's own class KDoc for the full
 * "why an app-scoped `object`, not a `viewModelScope`" argument — it applies
 * identically here (the Discogs consent toggle is flipped from a plain
 * `@Composable` Route whose own scope dies on navigation away, exactly the
 * narrow scope this loop must NOT be tied to).
 *
 * **[start]/[stop]/[nudge] are idempotent / no-op-safe** — [start] is safe to
 * call from the consent-flip handler AND the app-foreground resume signal
 * (mirroring [com.voxmachinaaudio.player.data.enrichment.EnrichmentForegroundResumeKick]'s
 * own idempotent-ensure posture); [nudge] is a no-op before the first [start]
 * (nothing to wake).
 */
internal object DiscogsAcquisitionController {
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var scanner: DiscogsScanner? = null
    @Volatile private var scannerController: DiscogsScanner.ScannerController? = null

    /**
     * Start the loop (constructing [DiscogsScanner] on first call, then reusing
     * it across subsequent start/stop cycles — [DiscogsScanner] holds no
     * cross-cycle mutable state beyond its wake signal). Mirrors
     * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController.start].
     */
    @Synchronized
    fun start(context: Context) {
        val appContext = context.applicationContext
        val controller = scannerController ?: buildController(appContext).also { scannerController = it }
        controller.start()
    }

    /** Stop the loop. A no-op if it was never started. */
    @Synchronized
    fun stop() {
        scannerController?.stop()
    }

    /** Wake the loop early — the consent-flip / restart / rescope / foreground
     *  trigger point, mirroring [DiscogsScanner.nudge]'s own best-effort
     *  contract. A no-op before the first [start] (nothing to wake). */
    fun nudge() {
        scanner?.nudge()
    }

    /** Ensure the loop is running AND wake it now — the composed idiom every
     *  restart / folder-rescope / foreground-resume trigger uses. [start] is
     *  idempotent and [nudge] is a no-op before the first start, so this is
     *  safe from any of those sites; naming it here removes the open-coded
     *  `start(); nudge()` pair from each caller. Mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController.startAndNudge]. */
    fun startAndNudge(context: Context) {
        start(context)
        nudge()
    }

    val isRunning: Boolean get() = scannerController?.isRunning == true

    private fun buildController(appContext: Context): DiscogsScanner.ScannerController {
        val governorShell = AndroidScanGovernorInputs(appContext)
        val governorInputs: () -> ScanGovernor.ScanGovernorInputs = {
            governorShell.snapshot(
                sessionActive = EngineSessionLivenessWitness.current,
                assayInFlight = LoudnessDecodeBroker.shared.assayInFlight,
            )
        }
        val db = AppDatabase.getInstance(appContext)
        val built = DiscogsScanner(
            pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
            discogsCandidateDao = db.discogsCandidateDao(),
            discogsAdmissionCandidateDao = db.discogsAdmissionCandidateDao(),
            songDao = db.songDao(),
            discogsClient = DiscogsApiClient.shared,
            governorInputs = governorInputs,
            discogsEgressConsentProvider = {
                EnrichmentPreferenceStore.readDiscogsEgressConsentEnabledOnce(appContext)
            },
            transactionRunner = { block -> db.withTransaction { block() } },
        )
        scanner = built
        return built.ScannerController(scope)
    }
}
