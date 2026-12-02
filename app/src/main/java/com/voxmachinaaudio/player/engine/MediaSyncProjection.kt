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

import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.common.MediaSyncState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Projection of engine state for MediaSession + notification. 250ms position cadence. */
internal class MediaSyncProjection(
    scope: CoroutineScope,
    playbackDiagnostics: StateFlow<PlaybackDiagnostics>,
    sessionActive: StateFlow<Boolean>,
    sessionPaused: StateFlow<Boolean>,
    currentSampleRateHz: () -> Int?,
    lastKnownOutputRateHz: () -> Int,
) {
    private val _state = MutableStateFlow(MediaSyncState())
    val state: StateFlow<MediaSyncState> = _state.asStateFlow()

    init {
        // Two coroutines by design (preserves 250ms MediaSession write cadence):
        //   1. Metadata coroutine: reacts immediately to queue/active/paused
        //      changes. Updates title/artist/art/isPlaying; on queue-generation
        //      change, coerces position to 0 and either publishes fresh per-track
        //      duration (if pacing is already coherent with the new queue) or
        //      holds the previous duration until the pacing poll below delivers
        //      coherent truth.
        //   2. Pacing poll (250ms): throttles position/duration writes to the
        //      MediaSession framework's preferred cadence. Level-triggered
        //      coherence check — only writes when
        //      `pacing.trackGeneration == queue.currentGeneration`. Stale pairs
        //      (mid-T14 window, any cross-flow race) fail the check and the
        //      poll skips the write, leaving the last coherent state visible.
        scope.launch {
            combine(
                playbackDiagnostics,
                sessionActive,
                sessionPaused,
            ) { diag, active, paused -> Triple(diag, active, paused) }
                .distinctUntilChanged { old, new ->
                    // Re-emit when metadata or generation-canon inputs change.
                    old.first.queue?.currentTrack?.uriString ==
                        new.first.queue?.currentTrack?.uriString &&
                        old.first.queue?.currentGeneration ==
                        new.first.queue?.currentGeneration &&
                        old.second == new.second && old.third == new.third
                }
                .collect { (diag, active, paused) ->
                    val queue = diag.queue
                    val track = queue?.currentTrack
                    val trackUri = track?.uriString
                    val queueGen = queue?.currentGeneration
                    val genChanged = queueGen != _state.value.lastKnownTrackGeneration
                    val sampleRate = currentSampleRateHz() ?: lastKnownOutputRateHz()
                    // Per-track truth (§PS7) — NOT session-cumulative targetFrames.
                    val pacingGen = diag.pacing?.trackGeneration
                    val pacingCoherent = queueGen != null && pacingGen != null &&
                        pacingGen == queueGen
                    val freshTarget = diag.pacing?.trackDurationFrames?.takeIf { it > 0 }
                    val durationMs = when {
                        // Coherent pacing for the new gen: publish fresh duration.
                        genChanged && pacingCoherent && freshTarget != null ->
                            freshTarget * 1000L / sampleRate
                        // Incoherent on gen-change: hold old duration until poll syncs.
                        genChanged -> _state.value.durationMs
                        else -> _state.value.durationMs
                    }
                    val positionMs = if (genChanged) 0L else _state.value.positionMs
                    _state.value = MediaSyncState(
                        title = track?.displayName,
                        artist = track?.artist,
                        albumArtUri = track?.albumArtUri,
                        durationMs = durationMs,
                        isPlaying = active && !paused,
                        positionMs = positionMs,
                        lastKnownTrackUri = trackUri,
                        lastKnownTrackGeneration = queueGen,
                    )
                }
        }
        scope.launch {
            while (true) {
                delay(250)
                val live = playbackDiagnostics.value
                val diag = live.pacing ?: continue
                // Generation-canon coherence gate — reject writes whenever the
                // pacing snapshot's generation doesn't match the queue's. Closes
                // the cross-flow race that survived the URI-match gate.
                val queueGen = live.queue?.currentGeneration ?: continue
                if (diag.trackGeneration != queueGen) continue
                val sampleRate = currentSampleRateHz() ?: lastKnownOutputRateHz()
                val posMs = diag.trackDeployedFrames * 1000L / sampleRate
                // Per-track truth (§PS7) — NOT session-cumulative targetFrames.
                val durMs = diag.trackDurationFrames * 1000L / sampleRate
                _state.value = _state.value.copy(positionMs = posMs, durationMs = durMs)
            }
        }
    }
}
