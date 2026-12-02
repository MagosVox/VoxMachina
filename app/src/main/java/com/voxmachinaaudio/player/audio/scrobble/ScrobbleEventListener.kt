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

package com.voxmachinaaudio.player.audio.scrobble

import java.time.Instant

/**
 * Listener interface through which [com.voxmachinaaudio.player.engine.PlaybackEngine]
 * reports session and frame-delivery events to the scrobble layer.
 *
 * All methods are called on the engine's internal threads. Implementations must not
 * perform I/O or block. [onFramesDelivered] and [onSeek] are called from the audio
 * hot path at ~100 Hz — they must be zero-allocation and inline-safe.
 *
 * Null [meta] in [onTrackSessionStarted] means the session has no library metadata
 * (file-picker source, future streaming). The orchestrator discards these events —
 * no tracker is armed, no scrobble fires.
 */
interface ScrobbleEventListener {
    fun onTrackSessionStarted(meta: ScrobbleMetadata?, startedAt: Instant)
    fun onTrackSessionEnded()

    /**
     * Called inline from the pacing loop with the number of frames delivered
     * in this chunk. The caller computes elapsedMs = frames * 1000L / outputRateHz
     * before calling — this interface receives elapsed milliseconds, not raw frames.
     * Implementations must be zero-allocation and non-blocking.
     */
    fun onFramesDelivered(elapsedMs: Long)
    fun onSeek()
}
