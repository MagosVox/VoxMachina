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

package com.voxmachinaaudio.player.service.scheduler

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import com.voxmachinaaudio.player.VoxLog
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Bound Malediction Daemon — a silent [AudioTrack] anchor whose sole purpose is
 * to charge the audioserver scheduler-shelter wake-lock chain to our UID via WorkChain,
 * reducing process-descheduling dropouts during app-launch contention.
 *
 * ### The Six Hexagrammatic Wards (construction-time summary)
 *
 * - **Ward I (Silent Throat):** only zero-buffers ever reach the [AudioTrack].
 *   Enforced structurally: constructor accepts no audio-data reference; all writes
 *   are dispatched through [SilentBufferProducer] which maintains a private zero
 *   buffer that never escapes its scope.
 * - **Ward II (Pinned Route):** the [AudioTrack] is built with
 *   [AudioTrack.Builder.setPreferredDevice] targeting the first
 *   [AudioDeviceInfo.TYPE_BUILTIN_SPEAKER] (or [AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE]
 *   as fallback). [RouteAuditingWriter] audits the routed device at every 50ms write
 *   cycle via a decoupled snapshot; Ward II violations trigger immediate tear-down.
 *   If no speaker candidate exists (Wear OS, Android Auto), the daemon refuses to bind.
 * - **Ward III (Severed Focus):** [DaemonAudioAttributes] uses [android.media.AudioAttributes.USAGE_UNKNOWN]
 *   + [android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION]; no audio-focus request is ever made.
 * - **Ward IV (Exorcised Lifecycle):** created only when [shouldBeBound] has been
 *   continuously `true` for ≥ 1 second (rising-edge settle, cancellable); destroyed
 *   immediately on flip-to-false. `resume`/`track-change`/DSP hot-swaps do not affect
 *   the daemon lifecycle.
 * - **Ward V (Witnessed Local State):** [DORMANT] / [BOUND] two-state public surface;
 *   internal [releasingInFlight] guard suppresses false-positive slow-tick violations
 *   during the AudioFlinger IPC release window.
 * - **Ward VI (Sealed Threshold):** enforced by the Lint rule in `:lint-checks`
 *   (`AudioFlingerOutputConfinementDetector`); this source set is the sole permitted
 *   importer of [android.media.AudioTrack] in the entire codebase.
 *
 * ### Constructor
 *
 * @param context Android context (service context).
 * @param shouldBeBound pre-derived conjunction flow from [PlaybackService]:
 *   `combine(usbGranted, audiblyPlaying, settingsEnabled) { u, p, s -> u && p && s }
 *   .distinctUntilChanged()`. The daemon owns only the 1s rising-edge settle;
 *   it does not know that three orthogonal predicates exist.
 * @param scope service-scope [CoroutineScope] under which the daemon's state machine
 *   and write loops run. Cancelled on [shutdown].
 */
class BoundMaledictionDaemon(
    private val context: Context,
    shouldBeBound: Flow<Boolean>,
    private val scope: CoroutineScope,
    /**
     * Dispatcher used for the AudioTrack.release() IPC coroutine.
     * Defaults to [Dispatchers.IO] in production.  Test-injectable so that the release
     * window can be driven by virtual time in unit tests (needed for the stale-predicate
     * birth race regression test — see Ward IV test in BoundMaledictionWardTest).
     */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /**
     * Artificial delay (ms) inserted at the start of the IO release coroutine.
     * Production default is 0 (no delay — real IPC latency is inherent in AudioFlinger).
     * Set to a non-zero value in tests to hold [releasingInFlight] true across a
     * virtual-time window so that the stale-predicate birth race can be exercised
     * deterministically without real AudioFlinger IPC.
     */
    private val releaseWindowTestDelayMs: Long = 0L,
) {


    /** Two-state diagnostic surface per Ward V. */
    enum class State { BOUND, DORMANT }

    private val _stateFlow = MutableStateFlow(State.DORMANT)

    /**
     * Observable two-state diagnostic surface per Ward V.
     * Collectors (e.g. PlaybackService) forward state changes to
     * [com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher.updateDaemonState]
     * so the daemon state surfaces through the canonical [com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics]
     * observable per `diag.P3` ("no parallel state machines").
     */
    val stateFlow: StateFlow<State> = _stateFlow.asStateFlow()

    /** Current state — convenience accessor backed by [stateFlow]. */
    val daemonState: State get() = _stateFlow.value


    /**
     * Set `true` at tear-down scheduling; cleared after [AudioTrack.release] returns.
     * Suppresses Ward V slow-tick false-positive violations during the 100ms–2s
     * AudioFlinger IPC release window. Public surface stays binary.
     */
    @Volatile private var releasingInFlight: Boolean = false

    /**
     * Tracks the most recent settled emission from [launchStateMachine].
     * Written on every `settled` value delivered to [launchStateMachine]'s collector
     * **before** dispatching to [attemptBind] or [scheduleTearDown].  Read by the
     * birth-gate polling waiter in [attemptBind] to guard against the stale-predicate
     * birth race (Ward IV conjunction violation):
     *
     * If [shouldBeBound] flips false during the AudioFlinger IPC release window,
     * [scheduleTearDown] early-returns (guard line) and never clears the desire.
     * Without this field the deferred waiter would call [attemptBind] after
     * [releasingInFlight] clears — binding when [shouldBeBound] is false.
     */
    @Volatile private var desiredBound: Boolean = false


    @Volatile private var audioTrack: AudioTrack? = null
    private var childScope: CoroutineScope? = null


    private val RISING_EDGE_SETTLE_MS = 1_000L
    private val SLOW_TICK_INTERVAL_MS = 7_000L

    companion object {
        private const val TAG = "BoundMaledictionDaemon"
        private const val SAMPLE_RATE = 44_100   // Hz — standard for sonification tracks
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_OUT_STEREO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT

        private val SPEAKER_WHITELIST = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
        )
    }

    init {
        launchStateMachine(shouldBeBound)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun launchStateMachine(shouldBeBound: Flow<Boolean>) {
        // Ward IV rising-edge settle — transformLatest cancels pending delay on flip-back.
        scope.launch {
            shouldBeBound
                .transformLatest { ready ->
                    if (ready) {
                        delay(RISING_EDGE_SETTLE_MS)
                        emit(true)
                    } else {
                        emit(false)
                    }
                }
                .collect { settled ->
                    desiredBound = settled
                    if (settled) {
                        attemptBind()
                    } else {
                        scheduleTearDown(reason = "shouldBeBound_false")
                    }
                }
        }
    }


    private fun attemptBind() {
        if (daemonState == State.BOUND) return

        if (releasingInFlight) {
            Log.d(TAG, "Birth gate: releasingInFlight=true — deferring bind")
            scope.launch {
                var waited = 0L
                while (releasingInFlight && waited < 3000L) {
                    delay(50)
                    waited += 50
                }
                // Re-read desiredBound after the release IPC completes: if shouldBeBound
                // flipped false during the release window, we must not bind.
                if (!releasingInFlight && desiredBound) {
                    attemptBind()
                } else {
                    Log.d(TAG, "Birth gate: skipping bind after release — " +
                            if (releasingInFlight) "timed out" else "desiredBound=false")
                }
            }
            return
        }

        // Ward II: select speaker candidate deterministically
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val speakerCandidate = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ?: audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE }

        if (speakerCandidate == null) {
            // No-BUILTIN_SPEAKER device class (Wear OS, Android Auto) — do not bind.
            Log.d(TAG, "No TYPE_BUILTIN_SPEAKER or TYPE_BUILTIN_SPEAKER_SAFE found — daemon refuses to bind")
            return
        }

        val minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        val bufSize = if (minBuf > 0) minBuf * 2 else 4096

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(DaemonAudioAttributes.build())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(CHANNEL_CONFIG)
                        .setEncoding(AUDIO_FORMAT)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            VoxLog.e(TAG, "AudioTrack.Builder failed — daemon will not bind", e)
            return
        }

        // Apply preferred-device hint post-build (Ward II pin, best-effort per AOSP docs).
        // setPreferredDevice returns false if the device is unavailable; daemon proceeds
        // and the write-cadence route audit will catch any mis-routing.
        track.setPreferredDevice(speakerCandidate)

        audioTrack = track

        val child = CoroutineScope(scope.coroutineContext + SupervisorJob())
        childScope = child

        try {
            track.play()
        } catch (e: Exception) {
            VoxLog.e(TAG, "AudioTrack.play() failed", e)
            cleanupTrack(track, child)
            return
        }

        RouteAuditingWriter(
            audioTrack = track,
            auditScope = child,
            onWardIIViolation = { reason ->
                Log.w(TAG, "Ward II violation ($reason) — scheduling tear-down")
                scheduleTearDown(reason = "ward_ii_$reason")
            },
        ).also { writer ->
            SilentBufferProducer(
                writer = writer,
                sampleRate = SAMPLE_RATE,
                producerScope = child,
            )
        }

        child.launch {
            while (isActive) {
                delay(SLOW_TICK_INTERVAL_MS)
                performSlowTick()
            }
        }

        _stateFlow.value = State.BOUND
        Log.i(TAG, "Daemon BOUND — speaker=${speakerCandidate.id} type=${speakerCandidate.type}")
    }


    /**
     * Schedule immediate tear-down. Falling-edge transitions are acted on at once
     * with no settle delay. The actual [AudioTrack.release] IPC is dispatched on
     * [Dispatchers.IO] to avoid blocking the caller (100ms–2s per AudioFlinger docs).
     */
    fun scheduleTearDown(reason: String) {
        if (releasingInFlight) return   // Already tearing down
        if (daemonState == State.DORMANT && audioTrack == null) return

        releasingInFlight = true
        val track = audioTrack
        val child = childScope
        audioTrack = null
        childScope = null

        // Cancel child scope first — stops the write loop and audit coroutine
        child?.cancel()

        // Publish DORMANT before the IPC (Ward V sequence step 3)
        _stateFlow.value = State.DORMANT
        Log.i(TAG, "Daemon DORMANT (reason=$reason) — IPC in-flight")

        scope.launch(ioDispatcher) {
            try {
                if (releaseWindowTestDelayMs > 0L) delay(releaseWindowTestDelayMs)
                track?.let {
                    try { it.stop() } catch (_: Exception) {}
                    try { it.release() } catch (_: Exception) {}
                }
                Log.d(TAG, "Tear-down IPC complete (reason=$reason)")
            } finally {
                releasingInFlight = false
            }
        }
    }

    /**
     * Suspend until the daemon is fully dormant (AudioTrack IPC completed or never started).
     *
     * Called by the [com.voxmachinaaudio.player.service.PlaybackService] flip FSM at
     * I-DAEMON-QUIESCED-BEFORE-HERETICAL. Waits first for the
     * [stateFlow] to emit [State.DORMANT] (published before AudioFlinger IPC), then polls
     * until [releasingInFlight] clears (IPC complete), bounded by [timeoutMs].
     *
     * If the daemon was already dormant (never had an AudioTrack, or was torn down before
     * this call), returns immediately.
     *
     * @param timeoutMs ceiling on total wait; default 3000ms. The AudioFlinger
     *   `AudioTrack.release()` IPC is documented at 100ms–2s; 3s is a conservative bound
     *   that prevents the flip from hanging indefinitely on a misbehaving audioserver.
     */
    suspend fun awaitDormant(timeoutMs: Long = 3_000L) {
        if (stateFlow.value == State.DORMANT && !releasingInFlight) return
        withTimeoutOrNull(timeoutMs) {
            // First: wait for the DORMANT state signal (published before IPC).
            // Uses flow.first { } which suspends until the predicate is true and then
            // returns — unlike collect { return@collect } which exits only the lambda
            // and never terminates the collection.
            stateFlow.first { it == State.DORMANT }
        }
        // Second: poll for releasingInFlight to clear (the IPC may still be in-flight
        // after DORMANT is published, per scheduleTearDown implementation).
        withTimeoutOrNull(timeoutMs) {
            while (releasingInFlight) {
                delay(20L)
            }
        }
        Log.d(TAG, "awaitDormant: daemon quiesced (releasingInFlight=${releasingInFlight})")
    }


    private fun performSlowTick() {
        if (releasingInFlight) return   // Suppress false positives during release window
        val track = audioTrack ?: return

        val playState = try { track.playState } catch (_: Exception) { -1 }
        if (playState != AudioTrack.PLAYSTATE_PLAYING) {
            Log.w(TAG, "Ward V slow-tick: playState=$playState — scheduling tear-down")
            scheduleTearDown("ward_v_play_state_$playState")
            return
        }

        val routed = track.routedDevice
        if (routed != null && routed.type !in SPEAKER_WHITELIST) {
            Log.w(TAG, "Ward V slow-tick: routed device type=${routed.type} not in whitelist — tear-down")
            scheduleTearDown("ward_v_route_${routed.type}")
        }
    }


    /** Called from [com.voxmachinaaudio.player.service.PlaybackService.onDestroy]. */
    fun shutdown() {
        scheduleTearDown(reason = "service_destroy")
    }


    /**
     * Test-only entry point that places the daemon directly into [State.BOUND] without
     * the 1s rising-edge settle delay. **Must not be called from production code.**
     *
     * Lint rule [com.voxmachinaaudio.player.lint.AudioFlingerOutputConfinementDetector]
     * flags any call to this method from outside `app/src/test/` or `app/src/androidTest/`.
     *
     * @param writer a [BufferWriter] test double that captures writes for assertion —
     *   bypasses all AudioTrack construction (no live audio hardware required on JVM runner).
     */
    @VisibleForTesting(otherwise = VisibleForTesting.NONE)
    internal fun bindForTesting(
        writer: BufferWriter,
        sampleRate: Int = SAMPLE_RATE,
        producerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) {
        val child = CoroutineScope(scope.coroutineContext + SupervisorJob())
        childScope = child

        SilentBufferProducer(
            writer = writer,
            sampleRate = sampleRate,
            producerScope = child,
            dispatcher = producerDispatcher,
        )

        // Ward V slow-tick omitted in test — writer is a mock; no AudioTrack to poll.
        _stateFlow.value = State.BOUND
    }


    private fun cleanupTrack(track: AudioTrack, child: CoroutineScope) {
        child.cancel()
        try { track.release() } catch (_: Exception) {}
        audioTrack = null
        childScope = null
    }
}
