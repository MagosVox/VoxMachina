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

package com.voxmachinaaudio.player.common

/**
 * Read-only projection of active pipeline state for MediaSession and notification sync.
 *
 * Pure Kotlin — no Android dependency (§I.6). The service maps this to
 * MediaSession metadata/playback state at the edge.
 *
 * This is a display projection, not a truth source. The active pipeline publishes it;
 * MediaSession and notification consume it. No back-channel.
 */
data class MediaSyncState(
    val title: String? = null,
    val artist: String? = null,
    val albumArtUri: String? = null,
    val durationMs: Long = -1L,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    /**
     * Tracks the URI of the last track the active pipeline observed so the
     * projection can detect track-identity changes and eagerly zero position/
     * duration until the pacing poll re-syncs. Not consumed by MediaSession;
     * purely a coherence field used internally by the projection.
     */
    val lastKnownTrackUri: String? = null,
    /**
     * Tracks the generation of the last queue snapshot the active pipeline's
     * metadata coroutine observed. Used for level-triggered coherence detection
     * against `PacingDiagnostics.trackGeneration` in the 250ms pacing poll.
     * Not consumed by MediaSession; purely a coherence field used internally by the projection.
     */
    val lastKnownTrackGeneration: Long? = null,
)
