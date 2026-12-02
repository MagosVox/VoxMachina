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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Common transport-verb interface implemented by both the USB engine adapter and the
 * heretical pipeline.
 *
 * ## Segregation contract
 *
 * This interface lives in `common/` and imports ONLY `kotlinx.coroutines.flow.*` and
 * `common.*` types. It must NEVER import `engine.*` or `heretical.*`. Both concrete
 * implementations may import their own pipeline internals; the interface itself remains
 * hermetically neutral — exactly like [PipelineDiagnostics].
 *
 * ## Scope
 *
 * The interface is drawn at the **transport-verb** level only:
 * - Play / pause / resume / stop / seek / skip.
 * - Observable state: [controllerState], [mediaSyncState], [diagnosticsFlow].
 * - Output ownership handoff: [acquireOutput] / [releaseOutput].
 * - Native gain passthrough: [setNativeGain].
 *
 * **Queue mutation** (`remove`, `move`, `append`, `shuffle`, `repeat`, `jumpToIndex`) is
 * NOT part of this interface. Each pipeline has structurally different queue-mutation
 * semantics (the engine owns its queue cursor internally via `QueueEventBridge`; heretical
 * delegates queue mutation to the shared `QueueManager` at the host). The host remains
 * the forked owner of queue-mutation methods — the interface deliberately excludes them.
 *
 * ## Command semantics
 *
 * [play] means "start or resume playback of the current queue position". The host has
 * already set the queue position via QueueManager before calling [play]. It does NOT
 * mean "load tracks and play" — that is `requestStartQueuePlayback` which stays host-forked.
 *
 * ## acquireOutput / releaseOutput
 *
 * These map the physical output-ownership handoff (USB isochronous acquisition vs
 * AudioTrack open). They are included here so the FSM can call them polymorphically on
 * the active pipeline during a flip, but the **flip FSM itself** (the OutputOwner machine
 * in `PlaybackService`) remains host-side — it owns the irreducible USB-release-leg
 * asymmetry (daemon quiescence, fd-close await, etc.).
 *
 * ## setNativeGain
 *
 * On the heretical side this maps directly to `HereticalPipeline.setNativeGain` (ReplayGain
 * linear gain applied to the AudioTrack). On the engine side the gain is managed internally
 * by the engine's own `GainController` — the adapter exposes the verb for future polymorphic
 * callers but its engine implementation is a no-op at the host level (the engine drives gain
 * state via its own internal path). This divergence is documented at [EnginePlaybackController].
 *
 * ## Companion type
 *
 * See [TransportState].
 */
public interface PlaybackController {


    /**
     * Pipeline-agnostic transport state for the observe-side host fork.
     *
     * Replaces the per-policy `flatMapLatest` forks in `PlaybackViewModel` that previously
     * branched between `engine.sessionActive`/`engine.sessionPaused` (USB) and
     * `hereticalPipeline.controllerState` (heretical).
     */
    public val controllerState: StateFlow<TransportState>

    /**
     * MediaSession / notification projection state.
     *
     * The host mirrors this to `MediaSession` playback state and the notification for both
     * pipelines. Under USB this is `engine.mediaSyncState`; under heretical it is
     * `hereticalPipeline.mediaSyncState`.
     */
    public val mediaSyncState: StateFlow<MediaSyncState>

    /**
     * Pipeline diagnostics — emits either [com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics]
     * (USB) or [com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics] (heretical).
     *
     * The host exposes a merged `Flow<PipelineDiagnostics>` via `service.pipelineDiagnosticsFlow`
     * (still derived via `flatMapLatest` off `selectedPolicy`); this field allows future callers
     * to reach diagnostics polymorphically via `activePipeline`.
     */
    public val diagnosticsFlow: Flow<PipelineDiagnostics>

    /**
     * Output sample rate of the currently active session, or null when idle.
     *
     * Used by the host to convert millisecond seek targets → frame positions
     * (`requestSeekTo`) at the correct probed rate. Under USB this is
     * `engine.currentSampleRateHz`; under heretical it is
     * `hereticalPipeline.currentSessionSampleRateHz`.
     */
    public val currentSessionSampleRateHz: Int?


    /**
     * Start playback of the current queue position, or resume if paused.
     *
     * On the heretical side this maps to `HereticalPipeline.play()` (or `.resume()` when
     * already paused — the adapter handles state-dependent dispatch internally).
     * On the engine side this maps to `engine.resume()` for an active-paused session,
     * `engine.tryRecovery()` for a bookmarked-dead session, or is otherwise a no-op;
     * the full Kept-Vow / recovery / scan logic stays in `requestPlay()` at the host level.
     *
     * The host's [com.voxmachinaaudio.player.service.PlaybackService.requestPlay] call
     * retains focus handling, the Kept-Vow debounce, and the USB-specific recovery path
     * OUTSIDE this interface. [play] is the inner verb called after those guards pass.
     */
    public suspend fun play()

    /** Pause the active session. No-op when no session is active. */
    public fun pause()

    /**
     * Resume a paused session.
     *
     * Distinct from [play]: resume does not request audio focus or perform recovery.
     * The host's [requestPlay] handles focus and delegates here when the session is Paused.
     */
    public fun resume()

    /**
     * Stop the active session and await full output release.
     *
     * Idempotent. On the heretical side this fully releases the AudioTrack before returning.
     * On the engine side this dispatches `stopPlayback()` which routes through the coordinator FSM.
     */
    public suspend fun stop()

    /**
     * Seek to [framePosition] from the track start at the output sample rate.
     *
     * On the heretical side this is seek-via-restart (stop + re-open at the given frame).
     * On the engine side this calls `engine.seekTo(framePosition)`.
     */
    public suspend fun seekTo(framePosition: Long)

    /**
     * Skip to the next track.
     *
     * On the heretical side: stop + `QueueManager.advance()` + play.
     * On the engine side: `engine.skipNext()`.
     */
    public suspend fun next()

    /**
     * Skip to the previous track.
     *
     * On the heretical side: `hereticalPipeline.previous()` (stop + retreat + play).
     * On the engine side: `engine.skipPrevious()`.
     */
    public suspend fun previous()

    /**
     * Set the output linear gain for both channels.
     *
     * On the engine (USB) side: the gain is managed by the engine's internal `GainController`
     * — this call is a no-op at the adapter level (see [EnginePlaybackController]).
     *
     * On the heretical side: this is a LEGACY VERB. When the float-domain gain stage is wired
     * (V.6-D6 path — always in production), [setNativeGain] is a NO-OP; RG updates are pushed
     * exclusively via `HereticalLifecycleManager.refreshGain` → `HereticalGainStage.updateGainState`
     * with a [GainState] carrying only the RG scalar. DVC and balance are OS-level controls.
     * When the gain stage is NOT wired (pre-D6 / degraded fallback), the legacy scalar path
     * collapses [left] and [right] to max and applies via [AudioTrack.setVolume].
     *
     * V.6-sweep-fix FIX 3: corrected — the former claim "maps directly to RG on the heretical
     * side" was false; the heretical production path ignores [setNativeGain] entirely when the
     * float gain stage is present.
     */
    public fun setNativeGain(left: Float, right: Float) // V.6-sweep-fix FIX 3

    /**
     * Apply audio-focus ducking to the active session.
     *
     * On the engine side this calls [com.voxmachinaaudio.player.engine.PlaybackEngine.duck]
     * which reduces USB output gain via `GainController.duck()`.
     *
     * On the heretical side the AudioTrack carries `USAGE_MEDIA` — Android auto-ducks it when
     * audio focus is transiently lost, so this is a documented no-op. The service still calls it
     * for both pipelines so the duck gain-state ([GainController.isDucked]) in `handleFocusAction`
     * remains symmetric across both paths.
     *
     * Routes all focus transport verbs through the polymorphic interface
     * so `handleFocusAction` never calls `engine.duck()` / `engine.unduck()` directly.
     */
    public fun duck()

    /**
     * Restore output gain after audio-focus ducking.
     *
     * Symmetric with [duck]. On the engine side calls
     * [com.voxmachinaaudio.player.engine.PlaybackEngine.unduck].
     * On the heretical side this is a no-op (Android auto-duck is self-restoring).
     *
     * V.5-D5(b).
     */
    public fun unduck()


    /**
     * Acquire the audio output hardware.
     *
     * On the heretical side: opens the AudioTrack and begins the first session.
     * On the engine side: registers USB receivers, calls `engine.setFidelityPolicy`,
     * then `engine.refreshDevice()` — the same steps as `acquireUsb()` in the service FSM.
     *
     * Called by the `OutputOwner` FSM inside the flip Mutex only. Never called while
     * another pipeline holds the output.
     */
    public suspend fun acquireOutput()

    /**
     * Release the audio output hardware.
     *
     * On the heretical side: stops the active session and releases the AudioTrack.
     * On the engine side: matches the heretical-release leg (`releaseOutput()` in
     * `flipHereticalToUsb`) — the USB-release leg (prepareUsbHandoff, daemon quiescence)
     * is too asymmetric to express here and stays in the service FSM directly.
     *
     * Called by the `OutputOwner` FSM inside the flip Mutex only.
     */
    public suspend fun releaseOutput()
}
