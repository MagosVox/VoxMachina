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

package com.voxmachinaaudio.player.engine

import com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason

/**
 * User-facing engine error with stable code and optional technical detail.
 *
 * Keyed by unique [id] (monotonic counter) — safe for Compose keys and
 * deterministic dismissal even when multiple errors share the same summary.
 *
 * [summary] is the humanized message shown collapsed (includes [code] suffix).
 * [detail] is the raw exception/internal text shown on expand (nullable).
 *
 * [typedReason] carries the structured [ProbeFailureReason] when this error
 * originates from a probe failure. Non-null for probe-failure paths; null for
 * all other engine error origins. UI consumers use [typedReason] to
 * render distinct, honest copy via
 * [com.voxmachinaaudio.player.engine.workflow.userVisibleCopy].
 */
data class EngineError(
    /** Unique instance id — monotonic, never reused. For Compose key + dismiss. */
    val id: Long,
    /** Stable error code (e.g., "E01"). Maps to ErrorCode constants. */
    val code: String,
    /** Humanized summary shown to the user. Includes "[EXX]" suffix. */
    val summary: String,
    /** Raw technical detail shown on expand. Null if no additional detail. */
    val detail: String? = null,
    /** Number of byte-identical occurrences folded into this entry. */
    val count: Int = 1,
    /**
     * TRUE only for present-tense halt-imperative state claims — the
     * "Playback halted — …" family — which assert playback is *currently*
     * stopped pending a DAC. The claim is falsified by the events that answer
     * its imperative: DAC ATTACH and SCAN-SUCCESS (and a recovery restart),
     * where `clearErrorsMatching { it.isHaltClaim }` supersede-clears it.
     *
     * FALSE for historical event reports (e.g. "Connection to DAC lost") — these
     * describe something that happened, not a claim about the present moment,
     * and remain true forever; they stand until the user dismisses them.
     *
     * Clearing a falsified present-tense state claim is charter-compliant
     * (continuing to display it is the actual truth violation); auto-clearing
     * historical reports would be erasing history and is forbidden.
     */
    val isHaltClaim: Boolean = false,
    /**
     * Typed probe failure reason. Non-null when this [EngineError] was produced by
     * a [ProbeFailureReason]-carrying failure (network open, auth, codec, SSRF refusal,
     * transcoding rejection). Null for non-probe error origins (DAC disconnect,
     * transport errors, etc.). Rendered via
     * [com.voxmachinaaudio.player.engine.workflow.userVisibleCopy].
     */
    val typedReason: ProbeFailureReason? = null,
    /**
     * Typed download failure reason — the download-path sibling of [typedReason].
     * Non-null only for errors bridged from
     * [com.voxmachinaaudio.player.service.DownloadCoordinator] failures; today that
     * is exactly the [DownloadFailureReason.MimeUnverifiable] cohort (E16), which
     * NowPlayingScreen routes to the canonical
     * [com.voxmachinaaudio.player.ui.components.MimeUnverifiableDialog] instead of
     * the error bubble. Null for every other error origin.
     */
    val downloadFailureReason: DownloadFailureReason? = null,
)

/**
 * The decode-failure notice ("File could not be decoded", [ErrorCode.TRANSPORT_ERROR], the text the
 * coordinator gives a failed decoder open) raised when a track's FFmpeg source ended where a decoded
 * frame changed shape. The track has played up to that frame and completed as at its natural end.
 * Raised by the engine lane through the coordinator inbox and by the service for the heretical lane;
 * the inbox folds repeats by count.
 */
fun decodeEndedAtShapeChangeNotice(id: Long): EngineError = EngineError(
    id = id,
    code = ErrorCode.TRANSPORT_ERROR,
    summary = "File could not be decoded [${ErrorCode.TRANSPORT_ERROR}]",
)
