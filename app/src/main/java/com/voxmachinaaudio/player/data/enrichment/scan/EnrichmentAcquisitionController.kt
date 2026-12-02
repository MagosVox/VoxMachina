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

import android.content.Context
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.enrichment.EnrichmentArtCacheImpl
import com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient
import com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient
import com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.scan.AndroidScanGovernorInputs
import com.voxmachinaaudio.player.data.loudness.scan.EngineSessionLivenessWitness
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore
import com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The activation-wiring assembly for the enrichment polling loop — mirrors
 * [com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionController]'s
 * own role for [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner]
 * exactly: assembles [EnrichmentScanner] from real production dependencies
 * and owns [EnrichmentScanner.ScannerController.start]/[EnrichmentScanner.ScannerController.stop]
 * as its sole entry points.
 *
 * **A singleton `object` with its OWN app-lifetime [CoroutineScope]
 * (deliberate divergence from [com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionController]'s
 * shape, which is a plain `class` constructed once inside
 * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]'s
 * `viewModelScope`).** The loudness controller can afford `viewModelScope`
 * because [com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore]'s
 * own consent flow is ALSO collected from that same `viewModelScope` — one
 * VM, one scope, one lifetime. Enrichment's two toggles
 * ([EnrichmentPreferenceStore.enrichmentEnabled]/[EnrichmentPreferenceStore.egressConsentEnabled])
 * are instead flipped from `MetadataArtworkRoute`, a plain `@Composable`
 * whose own `rememberCoroutineScope()` is destroyed on navigation away from
 * that screen — exactly the kind of narrow scope this loop must NOT be tied
 * to (the whole point is a driver that survives independent of which screen
 * is on top). A dedicated app-scoped [CoroutineScope] — the SAME
 * `SupervisorJob() + Dispatchers.IO` shape
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentForegroundResumeKick.scope]
 * already uses for this exact reason (that field's own KDoc) — is the
 * "runs while the app process is alive" mirror, without inventing a new
 * scoping idiom.
 *
 * **[start]/[stop] are idempotent, mirroring [EnrichmentScanner.ScannerController]'s
 * own idempotency** — safe to call from BOTH `onEnrichmentEnabledChanged`
 * and `onEgressConsentChanged` independently, since either
 * toggle alone is enough to want the loop alive (each loop half internally
 * rides through its OWN gate reading `false` — see [EnrichmentScanner]'s own
 * class KDoc). The call site is responsible for calling [stop] only once
 * BOTH toggles are off (mirrors two independent enable flags composing at
 * the caller, the same posture [EnrichmentPreferenceStore]'s own class KDoc
 * documents for its two flags generally).
 */
internal object EnrichmentAcquisitionController {
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var scanner: EnrichmentScanner? = null
    @Volatile private var scannerController: EnrichmentScanner.ScannerController? = null

    /**
     * Start the loop (constructing [EnrichmentScanner] on first call, then
     * reusing it across subsequent start/stop cycles — matches
     * [com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionController]'s
     * own "re-derives from scratch, no state to save" posture: re-using the
     * scanner instance costs nothing extra, since [EnrichmentScanner] itself
     * holds no cross-cycle mutable state beyond its wake signals).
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

    /** Wake both loops early — the app-foreground / consent-flip trigger
     *  point, mirroring [EnrichmentScanner.nudge]'s own best-effort contract.
     *  A no-op before the first [start] (nothing to wake). */
    fun nudge() {
        scanner?.nudge()
    }

    /** Ensure the loop is running AND wake it now — the composed idiom every
     *  restart / folder-rescope / foreground-resume trigger uses. [start] is
     *  idempotent and [nudge] is a no-op before the first start, so this is
     *  safe from any of those sites; naming it here removes the open-coded
     *  `start(); nudge()` pair (and its latent "forgot to nudge" bug class)
     *  from each caller. */
    fun startAndNudge(context: Context) {
        start(context)
        nudge()
    }

    val isRunning: Boolean get() = scannerController?.isRunning == true

    private fun buildController(appContext: Context): EnrichmentScanner.ScannerController {
        val governorShell = AndroidScanGovernorInputs(appContext)
        val governorInputs: () -> ScanGovernor.ScanGovernorInputs = {
            governorShell.snapshot(
                sessionActive = EngineSessionLivenessWitness.current,
                assayInFlight = LoudnessDecodeBroker.shared.assayInFlight,
            )
        }
        val db = AppDatabase.getInstance(appContext)
        val built = EnrichmentScanner(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            excludedFingerprintFolderDao = db.excludedFingerprintFolderDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            songDao = db.songDao(),
            candidateDao = db.enrichmentCandidateDao(),
            broker = LoudnessDecodeBroker.shared,
            decoderFactory = { LoudnessMeasurementDecoder(appContext) },
            acoustIdClient = AcoustIdApiClient.shared,
            musicBrainzClient = MusicBrainzApiClient.shared,
            coverArtClient = CoverArtArchiveClient.shared,
            artCache = EnrichmentArtCacheImpl(appContext.cacheDir),
            governorInputs = governorInputs,
            enrichmentEnabledProvider = { EnrichmentPreferenceStore.readEnrichmentEnabledOnce(appContext) },
            egressConsentProvider = { EnrichmentPreferenceStore.readEgressConsentEnabledOnce(appContext) },
            loudnessAcquisitionEnabledProvider = {
                LoudnessAcquisitionPreferenceStore.readAcquisitionEnabledOnce(appContext)
            },
        )
        scanner = built
        return built.ScannerController(scope)
    }
}
