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

// Lean session state for the heretical pipeline: AudioTrack-only, never USB ISO.
// No USB clock polling, transport counters, drift histograms, integrity digest or USB-clade fields.
// positionFrames / totalFrames / state only; no engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical.session

/**
 * Playback state for a heretical AudioTrack session.
 *
 * Lean replacement for [com.voxmachinaaudio.player.engine.session.SessionDiagnostics].
 * Carries only the fields the heretical pacing loop and its consumers need:
 * position, duration, and lifecycle state. No USB, no transport counters, no
 * drift histograms — those are USB-clade concerns.
 */
enum class HereticalSessionState {
    /** Pacing loop has not yet started or is initialising. */
    IDLE,
    /** Producer thread running; ring buffer filling; ready latch not yet counted down. */
    BUFFERING,
    /** Ready latch counted down; AudioTrack playing. */
    PLAYING,
    /** Pacing loop exited normally (source exhausted). */
    COMPLETED,
    /** Pacing loop exited due to an unrecoverable error. */
    ERROR,
}

/**
 * Snapshot emitted by the heretical pacing loop at regular intervals.
 *
 * @property positionFrames Frames rendered by AudioTrack so far (from
 *   `AudioTrack.getPlaybackHeadPosition`, extended to [Long]).
 * @property totalFrames Total frames in the source (sampleRate × durationSeconds).
 *   0 if unknown (e.g. live/unbounded stream).
 * @property state Current lifecycle state of the session.
 */
data class HereticalSessionSnapshot(
    val positionFrames: Long,
    val totalFrames: Long,
    val state: HereticalSessionState,
)
