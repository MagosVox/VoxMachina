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

package com.voxmachinaaudio.player.ui.diagnostics

import com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict

/**
 * Render-seam derivation of the network transcode-verdict row.
 *
 * Pure mapping from [TranscodingVerdict] to the SOURCE → DECODE peek row's value text +
 * color intent, extracted from [com.voxmachinaaudio.player.ui.components.RenderPipelineCard]
 * so it is testable in pure unit-test scope — mirrors
 * [com.voxmachinaaudio.player.ui.diagnostics.EnvelopeRenderDerivation]'s extract-and-test
 * pattern. [TranscodeRowContent.verified] stands in for the file-private `IntegrityVerified` /
 * `IntegrityNeutral` [androidx.compose.ui.graphics.Color] constants declared in
 * `RenderPipelineCard.kt` — this file does not depend on those file-private values, so the
 * composable maps the boolean to the concrete `Color` at the render seam (the tone is a
 * two-value state, so a boolean is the honest shape — an enum would model a third tone
 * the contract forbids).
 *
 * **Two-state contract:**
 *  - [TranscodingVerdict.Clean] → "Verified — no transcode evidence" / verified = true (warm amber).
 *  - [TranscodingVerdict.Unverifiable] → "Could not verify" / verified = false (neutral grey).
 *  - [TranscodingVerdict.Transcoded] never reaches this mapper in production — it is refused
 *    before playback opens (`AndroidPlaybackSourceResolver`'s Step 5 refusal check) and so
 *    never reaches `PlaybackDiagnostics.workflow.networkDescriptor.transcodingVerdict`. The
 *    `when` below is exhaustive over the sealed class regardless, and returns `null` for that
 *    branch — the row simply does not render for a verdict that cannot arrive.
 *  - `null` (no network descriptor — local-file session, or no session yet) → `null`. This
 *    null-check IS the network-vs-local visibility gate for the row; local sessions never carry
 *    a [TranscodingVerdict] (`OneFilePlaybackOrchestrator`'s `preparedNetworkDescriptor` stays
 *    null off the network path), so no separate lane/domain signal is needed.
 */
object TranscodeRowDerivation {

    data class TranscodeRowContent(
        val value: String,
        /** true → IntegrityVerified (warm amber); false → IntegrityNeutral (grey). See file KDoc. */
        val verified: Boolean,
    )

    fun derive(verdict: TranscodingVerdict?): TranscodeRowContent? = when (verdict) {
        null -> null
        TranscodingVerdict.Clean ->
            TranscodeRowContent("Verified — no transcode evidence", verified = true)
        TranscodingVerdict.Unverifiable ->
            TranscodeRowContent("Could not verify", verified = false)
        // Structurally unreachable here — Transcoded is refused before playback opens
        // (AndroidPlaybackSourceResolver Step 5), so it never reaches the diagnostics surface
        // this mapper reads from. Handled for `when` exhaustiveness only; renders nothing.
        is TranscodingVerdict.Transcoded -> null
    }

    /**
     * Cross-track identity predicate (closes the torn-publish window).
     * SHARED by every consumer that reads `PlaybackDiagnostics.workflow.networkDescriptor` —
     * currently the pipeline-peek transcode row (via [verdictForCurrentTrack], below) AND the
     * Advanced Diagnostics "NETWORK SOURCE" section (`AdvancedDiagnosticsScreen`). One home for
     * the identity check so the two consumers cannot drift.
     *
     * `PlaybackDiagnostics.source` and `PlaybackDiagnostics.workflow` are published by two
     * independent `MutableStateFlow.update{}` calls (`EngineDiagnosticsPublisher.setStaticTier`
     * vs `updateWorkflow`), and `workflow` is NOT cleared at a track transition — the transition
     * clears `source`/`render` only (`clearSourceRenderForTransition`), leaving the prior
     * track's whole `networkDescriptor` (observedContentType, rangeUnsupported, AND
     * transcodingVerdict) resident until the next `SessionCreated` coordinator dispatch refreshes
     * it. On a network→local (or network A→network B) skip a collector can therefore observe the
     * NEW track paired with the PRIOR track's descriptor, and because `distinctUntilChanged`
     * anchors on `trackUri` (already changed) that torn tuple is NOT suppressed — it emits.
     * Trusting the descriptor whenever it is merely non-null would then paint a network
     * "Verified" / "Clean" onto a local file that was never network-witnessed: the exact false
     * claim the Engine's fidelity-truth charter forbids (`charter.§I.1`).
     *
     * The window closes when a consumer trusts the descriptor ONLY when the workflow that
     * produced it is FOR the currently-displayed track. Both [workflowTrackUri] and
     * [currentTrackUri] are the `uriString` of the same type (`OneFilePlaybackRequest`), threaded
     * verbatim by `OneFilePlaybackOrchestrator` (`req.uriString`), so equality is exact and holds
     * iff the workflow snapshot belongs to the current track. A mismatch (or either side absent —
     * two nulls are NOT a match) yields `false`: the surface goes momentarily blank until the
     * correct descriptor republishes, the honest report while the value is genuinely unknown (diag.P4),
     * never a stale true claim.
     */
    fun workflowMatchesCurrentTrack(workflowTrackUri: String?, currentTrackUri: String?): Boolean =
        workflowTrackUri != null && workflowTrackUri == currentTrackUri

    /**
     * The pipeline-peek row's application of [workflowMatchesCurrentTrack]: returns [verdict]
     * only when the workflow that produced it is for the current track, else `null` (row absent).
     */
    fun verdictForCurrentTrack(
        workflowTrackUri: String?,
        currentTrackUri: String?,
        verdict: TranscodingVerdict?,
    ): TranscodingVerdict? =
        if (workflowMatchesCurrentTrack(workflowTrackUri, currentTrackUri)) verdict else null
}
