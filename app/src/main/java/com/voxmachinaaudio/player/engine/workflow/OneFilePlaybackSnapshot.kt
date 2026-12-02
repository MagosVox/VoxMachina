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

package com.voxmachinaaudio.player.engine.workflow

import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.network.NetworkStreamDescriptor
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionResult

/**
 * Immutable truth surface for the one-file playback workflow.
 *
 * Answers: what file, what format, what admission result, what transforms,
 * how long, how far, what went wrong.
 *
 * Coordinator truth is NOT embedded here — it is published as a separate
 * flow by the ViewModel. The UI composes both. This keeps workflow truth
 * and coordinator truth semantically distinct.
 */
data class OneFilePlaybackSnapshot(
    val state: OneFilePlaybackState,
    val request: OneFilePlaybackRequest?,
    val probedFormat: SourceFormat?,
    val admissionResult: SourceAdmissionResult?,
    val transformSummary: String?,
    val fileDurationMs: Long?,
    val targetFrames: Long?,
    val terminalResult: OneFilePlaybackResult?,
    val lastError: String?,
    /** "SOFTWARE_FLAC" or "SOFTWARE_FFMPEG", null if not yet probed. */
    val decoderChoice: String? = null,
    /** Probed MIME type (e.g. "audio/flac"), null if not yet probed. */
    val probedMimeType: String? = null,
    /** Source metadata assembled from probed truth. Sub-charter Law SR1, SR2. */
    val sourceMetadata: SourceMetadata? = null,
    /**
     * Network stream descriptor captured by [OneFilePlaybackOrchestrator.buildPipeline] for
     * HTTP sessions. Carries observedContentType, rangeUnsupported, and transcodingVerdict.
     * Always null for local-file sessions.
     */
    val networkDescriptor: NetworkStreamDescriptor? = null,
    /**
     * Live re-capture of [com.voxmachinaaudio.player.network.stream.NetworkInputStream.rangeUnsupported]
     * at snapshot time.
     *
     * - Null for local sessions (when [networkDescriptor] is also null). Semantically
     *   consistent: a null [networkDescriptor] means no network session; a null live field
     *   is the local-session sentinel.
     * - Boolean for network sessions — reflects the current value of the live
     *   `rangeUnsupported` flag on the active [com.voxmachinaaudio.player.audio.source.network.HttpPcmStreamSource],
     *   which may transition from `false` to `true` post-open on the first seek that
     *   receives HTTP 200. Updated on every snapshot tick.
     *
     * **Why live, not frozen:** [NetworkStreamDescriptor.rangeUnsupported] is captured at
     * `openNetworkPipeline` time — always `false`, because no seek has yet occurred.
     * A post-open seek that reveals server non-compliance flips the live flag on the
     * [com.voxmachinaaudio.player.network.stream.NetworkInputStream] instance but does not
     * update the frozen descriptor. Showing the frozen field would silently hide a real engine
     * observation — a `charter.§I.1` violation. This field provides the truthful live view
     * for Advanced Diagnostics (`diag.P4`).
     *
     * **Migration contract:** [NetworkStreamDescriptor.rangeUnsupported] (frozen, open-time)
     * remains the authoritative pre-condition for migration eligibility. Two fields,
     * two consumers, no conflict. Descriptor = "did the server refuse Range at open time?"
     * (always false under current flow); this field = "has any post-open seek
     * discovered Range-unsupported behaviour?"
     *
     * See [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator] for the
     * write-ordering invariants.
     */
    val networkRangeUnsupportedLive: Boolean? = null,
)
