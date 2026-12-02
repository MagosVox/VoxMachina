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

package com.voxmachinaaudio.player.service

import android.util.Log
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.common.MediaSyncState
import com.voxmachinaaudio.player.common.PipelineDiagnostics
import com.voxmachinaaudio.player.common.PlaybackController
import com.voxmachinaaudio.player.common.TransportState
import com.voxmachinaaudio.player.engine.PlaybackEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CoroutineScope

/**
 * Host-layer adapter implementing [PlaybackController] over [PlaybackEngine].
 *
 * ## Role
 *
 * This adapter is the USB pipeline's seat at the [PlaybackController] table. It wraps
 * [PlaybackEngine] so [PlaybackService] can hold one `activePipeline: StateFlow<PlaybackController>`
 * and dispatch transport verbs polymorphically, eliminating the ~35 per-verb
 * `if (outputOwner == Heretical)` forks.
 *
 * ## Host-layer classification
 *
 * This file lives in `service/` (NOT `engine/` or `heretical/`) and is explicitly permitted
 * to import `engine.*`. It is a host-layer adapter, not a pipeline class — the segregation
 * invariants enforced by [com.voxmachinaaudio.player.heretical.HereticalSegregationTest]
 * do not apply here.
 *
 * ## USB byte-identical delegation
 *
 * Every transport verb delegates to the **exact** engine call the prior USB arm of the
 * per-verb `if (outputOwner == Heretical) { ... } else { engine.<verb>() }` fork made.
 * No new indirection or transformation is introduced. The per-verb mapping is documented
 * inline.
 *
 * | Verb              | Delegated engine call               | Prior USB fork site               |
 * |-------------------|-------------------------------------|-----------------------------------|
 * | `play()`          | `engine.resume()`                   | `requestPlay` active-paused arm   |
 * | `pause()`         | `engine.pause()`                    | `requestPause` USB arm            |
 * | `resume()`        | `engine.resume()`                   | focus-regain / unduck path        |
 * | `stop()`          | `engine.stopPlayback()`             | `requestStopPlayback` USB arm     |
 * | `seekTo(frame)`   | `engine.seekTo(frame)`              | `requestSeekToFrame` USB arm      |
 * | `next()`          | `engine.skipNext()`                 | `requestSkipNext` USB arm         |
 * | `previous()`      | `engine.skipPrevious()`             | `requestSkipPrevious` USB arm     |
 * | `setNativeGain`   | no-op (see KDoc below)              | not called at host level          |
 * | `acquireOutput()` | no-op (FSM drives `acquireUsb()`)   | `acquireUsb()` in flip FSM        |
 * | `releaseOutput()` | no-op (FSM drives flip tear-down)   | `flipUsbToHeretical` tear-down    |
 *
 * ## setNativeGain — host-level no-op
 *
 * `PlaybackEngine` has no public `setNativeGain` method. Gain is managed internally by
 * the engine's own `GainController` (wired to `PacedStreamingSession.setNativeGain` via a
 * lambda at engine construction). The [PlaybackController] interface includes this verb for
 * future polymorphic callers and for the heretical path (which does have a direct
 * `AudioTrack.setStereoVolume` call). The engine adapter leaves it as a no-op.
 *
 * ## acquireOutput / releaseOutput — host-level no-op
 *
 * The USB output-ownership lifecycle (USB permission, `setFidelityPolicy`, `refreshDevice`,
 * daemon quiescence, fd-close await) is irreducibly asymmetric and is performed directly by
 * the [PlaybackService] flip FSM (`acquireUsb()`, `flipUsbToHeretical()`,
 * `flipHereticalToUsb()`). The interface verbs are present so the FSM can call them
 * polymorphically if needed in the future, but for the engine they are no-ops because the
 * FSM already handles everything before or after setting `activePipeline`.
 *
 * ## controllerState derivation
 *
 * Engine state is expressed via two independent `StateFlow<Boolean>` values
 * (`sessionActive` + `sessionPaused`). These are combined into a single
 * `StateFlow<TransportState>` via `combine`:
 * - active + !paused  → [TransportState.Playing]
 * - active + paused   → [TransportState.Paused]
 * - !active           → [TransportState.Idle]
 *
 * The engine's `Preparing` state is not directly visible at this API level — during
 * session construction, `sessionActive` is false; we map to `Idle` which is functionally
 * correct (the USB coordinator handles the prewarm / trial-job lifecycle internally).
 */
internal class EnginePlaybackController(
    private val engine: PlaybackEngine,
    scope: CoroutineScope,
) : PlaybackController {

    private companion object {
        private const val TAG = "EnginePlaybackController"
    }

    /**
     * Maps the engine's dual-boolean session state to [TransportState].
     *
     * Engine `sessionActive` + `sessionPaused` are independent StateFlows; `combine`
     * ensures every combination is reflected:
     * - active=true,  paused=false → [TransportState.Playing]
     * - active=true,  paused=true  → [TransportState.Paused]
     * - active=false, paused=*     → [TransportState.Idle]
     *   (during prewarm / after stop — the engine handles coordinator state internally)
     *
     * **Transient divergence from the prior USB arm (not byte-identical):** the pre-collapse
     * observe-side sourced `isPaused` directly from `engine.sessionPaused`. During session
     * assembly the SLM raises `_sessionPaused` before `_sessionActive`, so the old path briefly
     * reported a not-yet-active session as paused. This `combine` maps that window to [Idle]
     * (`isPaused=false`) — an improvement, but a changed emission sequence. Steady-state
     * (`active=true`) mapping is exact, so no consumer that reads paused-while-playing diverges.
     *
     * SharingStarted.Eagerly: consistent with [HereticalPipeline.controllerState] so the
     * [PlaybackService.activePipeline] consumers see the correct state immediately on flip.
     */
    override val controllerState: StateFlow<TransportState> =
        combine(engine.sessionActive, engine.sessionPaused) { active, paused ->
            when {
                active && !paused -> TransportState.Playing
                active && paused  -> TransportState.Paused
                else              -> TransportState.Idle
            }
        }.stateIn(scope, SharingStarted.Eagerly, TransportState.Idle)

    /** Delegates to [PlaybackEngine.mediaSyncState]. USB-identical. */
    override val mediaSyncState: StateFlow<MediaSyncState>
        get() = engine.mediaSyncState

    /** Delegates to [PlaybackEngine.playbackDiagnostics]. USB-identical. */
    override val diagnosticsFlow: Flow<PipelineDiagnostics>
        get() = engine.playbackDiagnostics

    /**
     * Delegates to [PlaybackEngine.currentSampleRateHz].
     *
     * USB-identical: prior `requestSeekTo` USB arm read `engine.currentSampleRateHz ?: return`.
     */
    override val currentSessionSampleRateHz: Int?
        get() = engine.currentSampleRateHz

    /**
     * Resumes a paused USB session. Maps to [PlaybackEngine.resume].
     *
     * **USB-identical:** the prior USB arm of `requestPlay` (service line ~4762) called
     * `engine.unduck(); engine.resume()` for the `sessionActive` case. The unduck is
     * handled by the service-level `requestPlay` before reaching this verb (focus and
     * state-dependent dispatch stay at the host). This verb is the "inner" resume call.
     *
     * Note: "start a new session" (cold start) is not within scope of this verb — that is
     * driven by `requestStartQueuePlayback` (host-forked) which calls `engine.startQueuePlayback`.
     * The interface's `play()` covers the "session already alive, currently paused" case for
     * the engine adapter.
     */
    override suspend fun play() {
        Log.d(TAG, "play() → engine.resume()")
        engine.resume()
    }

    /**
     * Pauses the USB session. Delegates to [PlaybackEngine.pause].
     *
     * USB-identical: prior `requestPause` USB arm called `engine.pause()`.
     */
    override fun pause() {
        Log.d(TAG, "pause() → engine.pause()")
        engine.pause()
    }

    /**
     * Resumes the USB session. Delegates to [PlaybackEngine.resume].
     *
     * USB-identical: focus-regain / unduck paths called `engine.resume()`.
     */
    override fun resume() {
        Log.d(TAG, "resume() → engine.resume()")
        engine.resume()
    }

    /**
     * Stops the USB session. Delegates to [PlaybackEngine.stopPlayback].
     *
     * USB-identical: prior `requestStopPlayback` USB arm called `engine.stopPlayback()`.
     */
    override suspend fun stop() {
        Log.d(TAG, "stop() → engine.stopPlayback()")
        engine.stopPlayback()
    }

    /**
     * Seeks to [framePosition]. Delegates to [PlaybackEngine.seekTo].
     *
     * USB-identical: prior `requestSeekToFrame` USB arm called `engine.seekTo(framePosition)`.
     */
    override suspend fun seekTo(framePosition: Long) {
        Log.d(TAG, "seekTo(frame=$framePosition) → engine.seekTo()")
        engine.seekTo(framePosition)
    }

    /**
     * Skips to the next track. Delegates to [PlaybackEngine.skipNext].
     *
     * USB-identical: prior `requestSkipNext` USB arm called `engine.skipNext()`.
     */
    override suspend fun next() {
        Log.d(TAG, "next() → engine.skipNext()")
        engine.skipNext()
    }

    /**
     * Skips to the previous track. Delegates to [PlaybackEngine.skipPrevious].
     *
     * USB-identical: prior `requestSkipPrevious` USB arm called `engine.skipPrevious()`.
     * [PlaybackEngine.skipPrevious] defaults `elapsedMs = 0L` — same as the prior direct call.
     */
    override suspend fun previous() {
        Log.d(TAG, "previous() → engine.skipPrevious()")
        engine.skipPrevious()
    }

    /**
     * No-op on the engine adapter.
     *
     * The engine manages native gain internally via its `GainController` (wired to
     * `PacedStreamingSession.setNativeGain` via a construction-time lambda). There is
     * no public `setNativeGain` on `PlaybackEngine`, and the service never called one
     * directly on the USB arm. See class KDoc for full rationale.
     */
    override fun setNativeGain(left: Float, right: Float) {
        // No-op — engine manages gain internally. See class KDoc.
    }

    /**
     * Reduces USB output gain for audio-focus ducking. Delegates to [PlaybackEngine.duck].
     *
     * USB-identical: prior `handleFocusAction` DUCK arm called `engine.duck()` directly.
     * V.5-D5(b): moved behind the [PlaybackController] interface so `handleFocusAction`
     * can dispatch polymorphically and the raw `engine.duck()` call site is eliminated
     * from `PlaybackService`.
     */
    override fun duck() {
        Log.d(TAG, "duck() → engine.duck()")
        engine.duck()
    }

    /**
     * Restores USB output gain after audio-focus ducking. Delegates to [PlaybackEngine.unduck].
     *
     * USB-identical: prior `handleFocusAction` UNDUCK / PAUSE arms called `engine.unduck()`
     * directly. V.5-D5(b).
     */
    override fun unduck() {
        Log.d(TAG, "unduck() → engine.unduck()")
        engine.unduck()
    }

    /**
     * No-op on the engine adapter.
     *
     * USB output acquisition (`acquireUsb()` in the service FSM) is performed directly
     * by [PlaybackService] before `activePipeline` is set to this adapter. The FSM owns
     * the full USB bring-up sequence (USB permission, fidelity policy, refreshDevice,
     * MediaSession local mode, outputOwner transition) which is irreducibly asymmetric
     * and must remain host-side. See class KDoc for full rationale.
     */
    override suspend fun acquireOutput() {
        // No-op — USB acquisition is driven directly by the PlaybackService flip FSM.
        // See class KDoc.
    }

    /**
     * No-op on the engine adapter.
     *
     * USB release (`flipUsbToHeretical` tear-down: prepareUsbHandoff, fd-close await,
     * daemon quiescence) is driven directly by [PlaybackService] and is irreducibly
     * asymmetric. The interface verb is present for interface completeness; the engine
     * adapter does not need to perform any additional steps here. See class KDoc.
     */
    override suspend fun releaseOutput() {
        // No-op — USB release is driven directly by the PlaybackService flip FSM.
        // See class KDoc.
    }
}
