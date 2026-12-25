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

// Produces common.MediaSyncState from heretical session state.
// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical.diagnostics

import com.voxmachinaaudio.player.common.MediaSyncState
import com.voxmachinaaudio.player.heretical.HereticalQueueSource
import com.voxmachinaaudio.player.heretical.session.HereticalSessionState
import com.voxmachinaaudio.player.heretical.session.HereticalSessionSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Produces [MediaSyncState] from heretical pipeline state for MediaSession and notification sync.
 *
 * The service-level MediaSession subscribes to a pipeline-agnostic [Flow]<[MediaSyncState]>. This class is the heretical
 * pipeline's contribution to that merger.
 *
 * ## Update flow
 *
 * [update] is called by [com.voxmachinaaudio.player.heretical.session.HereticalLifecycleManager]
 * whenever a new [HereticalSessionSnapshot] is produced by the pacing loop, and on track-change
 * events from [HereticalQueueWorker]. The projection reads metadata from [queueSource] at
 * update time — this is a pull, not a push, consistent with the dead-branch precedent at
 * `MediaSyncProjection.kt`.
 *
 * ## Coherence
 *
 * Position is derived from [HereticalSessionSnapshot.positionFrames] and [sampleRateHz]
 * captured at session open. On track advance the projection emits a zero-position state
 * immediately (mirrors the USB pipeline's track-advance zero-fence).
 *
 * Carries zero `engine.*` or `audio.*` imports — heretical's own `common/` + `heretical/` only.
 */
public class HereticalMediaSyncProjection(
    private val queueSource: HereticalQueueSource,
) {

    private val _state = MutableStateFlow(MediaSyncState())

    /** The current MediaSyncState. The service merges this with the USB pipeline's projection. */
    public val state: StateFlow<MediaSyncState> = _state.asStateFlow()

    /**
     * Update the projection from the latest [HereticalSessionSnapshot].
     *
     * Called by [HereticalLifecycleManager] on every pacing-loop snapshot and on
     * track-change events.
     *
     * @param snapshot Current pacing snapshot, or null when no session is active
     *   (pipeline is Idle/Stopped).
     * @param sampleRateHz Sample rate of the active session (for frame→ms conversion).
     *   Irrelevant when [snapshot] is null.
     * @param probedDurationMs Track duration probed from [MediaFormat.KEY_DURATION] by
     *   [com.voxmachinaaudio.player.heretical.source.MediaExtractorPcmSource.open], else the
     *   opened FFmpeg source's. When > 0 it is shown. -1 signals "unknown" → falls back to a local
     *   library row's stored length ([HereticalQueueSource.currentTrackStoredDurationMs]),
     *   then to [HereticalQueueSource.currentTrackDurationMs] (-1 in production).
     */
    public fun update(
        snapshot: HereticalSessionSnapshot?,
        sampleRateHz: Int,
        probedDurationMs: Long = -1L,
        /** Keep the published song while the queue names one not yet heard; asked after the queue is read. */
        holdSong: () -> Boolean = { false },
    ) {
        val isPlaying = snapshot?.state == HereticalSessionState.PLAYING

        val rawPositionMs = if (snapshot != null && sampleRateHz > 0) {
            (snapshot.positionFrames * 1000L) / sampleRateHz
        } else {
            0L
        }

        // Prefer the probed duration (MediaExtractor's, else the opened source's), then the library's stored
        // length (display only), then the queue-source value.
        val effectiveDurationMs = if (probedDurationMs > 0L) probedDurationMs else storedOrQueueDurationMs()

        // The room's decay plays out past the last content frame: the published position never runs past the known duration.
        val positionMs = if (effectiveDurationMs > 0L) minOf(rawPositionMs, effectiveDurationMs) else rawPositionMs

        val next = MediaSyncState(
            title = queueSource.currentTrackTitle,
            artist = queueSource.currentTrackArtist,
            albumArtUri = queueSource.currentTrackAlbumArtUri,
            durationMs = effectiveDurationMs,
            isPlaying = isPlaying,
            positionMs = positionMs,
            lastKnownTrackUri = queueSource.currentTrackUri,
        )
        _state.value = if (!holdSong()) next else _state.value.copy(
            // The heard song's length, not the queue's.
            durationMs = if (probedDurationMs > 0L) probedDurationMs else _state.value.durationMs,
            isPlaying = isPlaying,
            positionMs = if (probedDurationMs > 0L) minOf(rawPositionMs, probedDurationMs) else rawPositionMs,
        )
    }

    /** The stored length when positive (display only), else [HereticalQueueSource.currentTrackDurationMs]. */
    private fun storedOrQueueDurationMs(): Long =
        queueSource.currentTrackStoredDurationMs.takeIf { it > 0L } ?: queueSource.currentTrackDurationMs

    /** Emit a stopped/idle state — called when the pipeline is fully stopped. */
    public fun reset() {
        _state.value = MediaSyncState(
            title = queueSource.currentTrackTitle,
            artist = queueSource.currentTrackArtist,
            albumArtUri = queueSource.currentTrackAlbumArtUri,
            durationMs = queueSource.currentTrackDurationMs,
            isPlaying = false,
            positionMs = 0L,
            lastKnownTrackUri = queueSource.currentTrackUri,
        )
    }
}
