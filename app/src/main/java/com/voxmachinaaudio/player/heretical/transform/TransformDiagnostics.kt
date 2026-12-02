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

// MIRROR: copied from audio/transform/TransformDiagnostics.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: imports heretical.transform.{TransformationRequirement, ChannelLayout}.
package com.voxmachinaaudio.player.heretical.transform

/**
 * Lightweight diagnostics for a PCM transformation stage.
 *
 * Separate from decode, transport, and session diagnostics.
 */
data class TransformDiagnostics(
    /** Which transformation is being applied. */
    val transformationType: TransformationRequirement,
    /** Sample rate of the upstream source (unchanged by transform). */
    val upstreamSampleRateHz: Int,
    /** Channel count of the upstream source. */
    val upstreamChannelCount: Int,
    /** Channel count of the transform output. */
    val outputChannelCount: Int,
    /** Total frames read from upstream. */
    val framesRead: Long,
    /** Total frames emitted downstream. */
    val framesEmitted: Long,
    /** Resolved channel layout used for downmix, or null if not a downmix transform. */
    val resolvedLayout: ChannelLayout? = null,
    /** Number of output samples clamped during THIS transform stage (the multichannel downmix's own clamp).
     *  A per-stage figure with no production reader, kept as is (the downmixes run
     *  before the resampler and are a known-issue, not counted). It is NOT the session carrier: the
     *  per-session, per-site clip counts are `common.SessionClipLedger` / `SessionClipCounts`. A DETECTOR
     *  on a FORCER (the downmix clamp); no clamp depends on it. */
    val clippedSamples: Long = 0,
)
