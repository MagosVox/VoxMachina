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

// Pacing loop for the AAudio EXCLUSIVE MMAP NOIRQ transport.
// Reconnect-context params + signal channel + swapSink.
// Zero engine.* or audio.* imports (charter.H1).
package com.voxmachinaaudio.player.heretical.session

import android.os.PowerManager
import android.os.Process
import android.util.Log
import com.voxmachinaaudio.player.heretical.HereticalPipelineEvent
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.source.StreamCutException
import com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.locks.LockSupport

/**
 * Pacing-loop implementation for the AAudio EXCLUSIVE MMAP NOIRQ transport ([HereticalAAudioSink]).
 *
 * ## Parallel-loop rationale (why this is NOT an extension of [HereticalStreamingSession])
 *
 * [HereticalStreamingSession] drives the AudioTrack path via a push/single-[isFloatPath]
 * two-branch loop. The AAudio EXCLUSIVE path differs structurally in three ways that make
 * inheritance or branch-grafting wrong:
 *
 * 1. **Pull / ring model**: the AAudio data callback pulls from the SPSC ring independently of
 *    the producer (this pacing loop). The synchronization contract is ring-fill, not write-block.
 *    [HereticalStreamingSession]'s push semantics assume a blocking AudioTrack.write() that
 *    applies back-pressure directly; that assumption does not hold here.
 *
 * 2. **Three-arm model**: the AAudio path needs three pacing arms ([readFloat] × [writeFloat]
 *    × [NarrowingPlan]) vs. AudioTrack's two ([isFloatPath]). The narrowing arm (Arm 2:
 *    `readFloat=true, writeFloat=false`) has no AudioTrack equivalent — AudioTrack always
 *    consumes what you push; AAudio EXCLUSIVE can only receive what its realized format accepts.
 *
 * 3. **[start]/[stop] lifecycle**: AAudio streams are open+started by the factory FSM at COMMIT
 *    time; the pacing loop writes immediately with no second open/start. AudioTrack's session
 *    lifecycle differs — the session itself calls `sink.start()` at the beginning of the loop.
 *
 * **Maintenance seam**: the teardown/pause/resume lifecycle in [start]'s `finally` block and
 * the pause-handling branch inside the loop MUST be kept in sync with the analogous logic in
 * [HereticalStreamingSession]. Any change to one's teardown/pause/resume contract (e.g., new
 * WakeLock release ordering, new `dispatchEvent` call on error) must be reflected in the other.
 * This seam is load-bearing: both loops close the sink and sources in `finally`; diverging the
 * teardown ordering has caused bugs in analogous parallel-loop patterns in the Engine.
 *
 * ## sessionStateMutex
 *
 * [sessionStateMutex] is the single serialization point for session-state mutations that must
 * be atomic across the factory's COMMIT phase and the reconnect worker's sink-swap phase:
 *
 * - **COMMIT** ([HereticalSessionFactory.createForPenitent]): holds the mutex across
 *   [buildOutputChain]-at-realizedRateHz + narrowing-plan install + posture transition.
 *   (resampler born at realizedRateHz; offerTargetRate is
 *   NOT called at first COMMIT. It is retained only as an input-rate lever for legitimate
 *   input-rate changes post-COMMIT.)
 * - **[HereticalReconnectWorker.onNewSinkReady]**: acquires the same mutex before installing
 *   the new sink so no concurrent mutation races with COMMIT state.
 *
 * COMMIT and [HereticalReconnectWorker.onNewSinkReady] are the two holders; the contract
 * keeps either from introducing a lock ordering hazard.
 *
 * No deadlock risk with the pacing thread: the pacing thread never acquires [sessionStateMutex]
 * (it reads `sink` directly via the volatile-friendly AAudio write path). The mutex only
 * protects the factory→reconnect worker state transition, not the hot path.
 *
 * Companion to [HereticalStreamingSession] (AudioTrack path). Owns three pacing-loop arms:
 *
 * **Arm 0** — `readFloat=false, writeFloat=false`: integer source → integer EXCLUSIVE sink
 * (2-word badge). [byteSource] must be non-null; reads via [HereticalAudioSource.read], writes
 * via [HereticalSink.writeBytes].
 *
 * **Arm 1** — `readFloat=true, writeFloat=true`: float source or DSP-active → float EXCLUSIVE
 * sink. [floatSource] must be non-null; reads via [PcmFloatSource.readInterleaved], writes via
 * [HereticalSink.writeFloat].
 *
 * **Arm 2** (third arm) — `readFloat=true, writeFloat=false`: float-read → integer-EXCLUSIVE
 * sink via [HereticalPcmPacker]. [floatSource] must be non-null; packed bytes written via
 * [HereticalSink.writeBytes]. Active when DSP is on but only integer-EXCLUSIVE was granted,
 * or when a float source meets an integer-EXCLUSIVE endpoint.
 *
 * ## Fourth-corner invariant
 *
 * `readFloat=false, writeFloat=true` is impossible by construction. Enforced at session entry:
 * ```kotlin
 * check(!(!readFloat && writeFloat)) { "impossible: integer read → float write" }
 * ```
 *
 * ## WriteResult handling
 *
 * - [WriteResult.Consumed] → continue loop.
 * - [WriteResult.Closed] → exit cleanly.
 * - [WriteResult.Reconnecting] → park briefly; reconnect worker restores sink state.
 * - [WriteResult.Error] → throw → ERROR terminal state.
 *
 * ## Thread discipline
 *
 * [start] runs on the calling thread (elevated to [Process.THREAD_PRIORITY_URGENT_AUDIO]).
 * [stop], [pause], [resume] are called from the lifecycle thread via `@Volatile` flags.
 * [updateGain] is safe from any thread via [HereticalGainStage.updateGainState].
 *
 * Zero [engine.*] / [audio.*] imports (charter.H1).
 */
internal class HereticalAAudioStreamingSession(
    /** G-CLIP: the session build's clip ledger; the narrowing packer's clamp count lands here (null in tests). */
    private val clipLedger: com.voxmachinaaudio.player.common.SessionClipLedger? = null,
    /**
     * The AAudio sink, already opened and STARTED-confirmed by the factory FSM at COMMIT time.
     * The pacing loop starts writing immediately; no second open/start call.
     *
     * Promoted to @Volatile var so [swapSink] can install a fresh sink under
     * [sessionStateMutex] during disconnect recovery.
     */
    private @Volatile var sink: HereticalAAudioSink,
    /**
     * Float-domain source (resampler / DSP / gain chain). Used by Arm 1 and Arm 2.
     * Must be non-null when [readFloat]=true. Ignored when [readFloat]=false.
     */
    private val floatSource: PcmFloatSource?,
    /**
     * Integer-domain byte source. Used by Arm 0 only.
     * Must be non-null when [readFloat]=false. Ignored when [readFloat]=true.
     */
    private val byteSource: HereticalAudioSource?,
    private val targetFrames: Long,
    /** Output sample rate in Hz (realized by the AAudio stream at COMMIT time). */
    val sampleRateHz: Int,
    /** Frames per burst as negotiated by the AAudio stream at COMMIT time. */
    val framesPerBurst: Int,
    /** Wake lock acquired by the factory for the session duration. */
    private val wakeLock: PowerManager.WakeLock?,
    /** Diagnostic snapshot for this session. */
    val diagnosticSnapshot: HereticalDiagnosticsSnapshot,
    /** Probed track duration in ms; -1 when unknown. */
    val probedDurationMs: Long = -1L,
    /** Injected event dispatcher (contamination-severed engine/coordinator/queue event channel). */
    private val dispatchEvent: (HereticalPipelineEvent) -> Unit,
    /** Seek offset in frames (absolute track position at session start, 0 for start-of-track). */
    val seekBaseFrames: Long = 0L,
    /**
     * Pacing-loop read shape.
     * - `false`: Arm 0 — [byteSource] must be non-null.
     * - `true`: Arm 1 or Arm 2 — [floatSource] must be non-null.
     */
    private val readFloat: Boolean,
    /**
     * Pacing-loop write shape.
     * - `true` + [readFloat]=true: Arm 1 — float write via [HereticalSink.writeFloat].
     * - `false` + [readFloat]=true: Arm 2 — [narrowingPlan] packs float → bytes;
     *   writes via [HereticalSink.writeBytes].
     * - `false` + [readFloat]=false: Arm 0 — integer write via [HereticalSink.writeBytes].
     * The combination `readFloat=false, writeFloat=true` is impossible; enforced by check().
     */
    private val writeFloat: Boolean,
    /**
     * Non-null when Arm 2 is active (`readFloat=true, writeFloat=false`).
     * Describes the [HereticalPcmPacker] step between floatSource.readInterleaved and sink.writeBytes.
     */
    private val narrowingPlan: NarrowingPlan?,
    /**
     * Bytes per stereo frame at the realized AAudio integer format.
     * Used for byte-buffer sizing in Arm 0 and Arm 2.
     * 0 when Arm 1 (float write) is active.
     */
    private val bytesPerFrame: Int,
    /**
     * Float-domain gain stage reference. Non-null when RG is active.
     * Gain is already applied upstream in [floatSource]; [updateGain] updates the stage's
     * [AtomicReference] for the pacing thread to pick up on the next chunk.
     */
    private val gainStage: HereticalGainStage? = null,
    /**
     * Live resampler for filter-mode hot-swap. Exposed for the lifecycle
     * manager to call [HotSwappableResamplerSource.offerFilterMode] or
     * [HotSwappableResamplerSource.offerTargetRate] without holding a broader pipeline reference.
     */
    val resampler: HotSwappableResamplerSource? = null,
    /**
     * The resampler's unowned inner chain (decode → channel-conform → DSP chain).
     *
     * [HotSwappableResamplerSource.close] deliberately does NOT close its `inner` — the resampler
     * treats its inner as session-owned (see [HotSwappableResamplerSource] KDoc §"Ownership model").
     * This session holds the reference here and closes it on every teardown path so the native
     * decoder handle and dup'd FD are released.
     *
     * Null when the chain was already closed before session construction:
     *  - **Case A (confirmed passthrough)**: [resolvePassthroughSource]'s `closeFloat` lambda
     *    called `sourceResult.resamplerInnerChain?.close()` — passing null here avoids a
     *    double-close.
     *  - **Arm-0 geometry abort**: the abort site closes `resamplerInnerChain` before returning
     *    [PenitentDecision.Aborted], so the session is never constructed on that path.
     *
     * On Cases B and C (float arm, non-passthrough or passthrough-disconfirmed) the factory
     * passes `sourceResult.resamplerInnerChain` here; this session owns its teardown.
     *
     * Mirrors [HereticalStreamingSession.sessionSource].
     */
    private val sessionSource: PcmFloatSource? = null,
    // ── Reconnect-context params ─────────────────────────────────────────────────
    // Threaded through from the factory COMMIT so the lifecycle manager's reconnect observer
    // can invoke [HereticalReconnectWorker.runReconnect] with the correct parameters without
    // needing to hold a factory reference at that callsite.
    /**
     * Route that was active when the session was committed.
     * [HereticalReconnectWorker.runReconnect] uses this for BT/UsbShared short-circuit logic.
     */
    val reconnectRoute: HereticalRouteSelection = HereticalRouteSelection.BuiltInSpeaker,
    /**
     * AAudio format constant ([HereticalAAudioSink.AAUDIO_FORMAT_PCM_FLOAT] or
     * [HereticalAAudioSink.AAUDIO_FORMAT_PCM_I16]) that was requested at COMMIT time.
     * The reconnect worker opens a fresh sink with the same format.
     */
    val reconnectRequestedFormat: Int = HereticalAAudioSink.AAUDIO_FORMAT_PCM_FLOAT,
    /**
     * The source's origin depth (0 = unknown/float origin) the first sink was opened with. The
     * reconnect worker opens its fresh sink with the SAME depth, so a reconnect never narrows L10.
     */
    val reconnectOriginDepthBits: Int = 0,
    /**
     * [android.media.AudioDeviceInfo.getId] of the device that was active at COMMIT time.
     * The reconnect worker targets the same device.
     */
    val reconnectDeviceId: Int = 0,
    /**
     * Source format for the current track — threads through to [HereticalReconnectWorker]
     * so post-reconnect [HereticalPosture.PenitentGranted] carries a truthful [Transformation].
     * REQUIRED (no default): a 48k/16 sentinel default would silently mislabel a hi-res reconnect
     * badge under rate-adaptivity. The sole caller (the factory) always
     * supplies the real decoded source format. (The factory passes `decodedSelectorFormat` — derived from `sourceResult.sourceSampleRateHz`
     * / `sourceBitDepth` / `isFloat` — rather than the placeholder `sourceFormat` parameter.)
     */
    val reconnectSourceFormat: SourceFormat,
    /**
     * Whether DSP is structurally active — threads through to [HereticalReconnectWorker]
     * for modifier precedence (DSP > RESAMPLE > REPACK).
     */
    val reconnectDspActive: Boolean = false,
    /**
     * Covenant-witnessed canonical device key,
     * resolved in [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory.create]
     * via `selectCanonicalDeviceKeyByName(productName)` BEFORE this session was constructed.
     *
     * Null for non-USB routes or un-witnessed USB DACs (honest-null posture — per-route
     * ladders silently exclude via IS NOT NULL filter; listener-scope ladders credit normally).
     *
     * The GRANTED path uses [HereticalAAudioSink], NOT `mapDeviceInfoToRoute`, so the deviceKey
     * CANNOT come from the diagnostics snapshot's `outputRoute`. It MUST come from this
     * carried property (no shortcut via `outputRoute`).
     *
     * Read-only: set once at construction; never mutated.
     */
    val resolvedDeviceKey: String? = null,
    /**
     * Posture captured at outcome-determination
     * INSIDE [start], BEFORE the teardown `finally` block emits [HereticalPosture.Closed].
     *
     * Written by [start]'s pacing loop at the moment it determines the terminal outcome
     * (natural-EOS, stop, or mid-session degrade). The [HereticalLifecycleManager.emitWaywardTelemetry]
     * helper reads this AFTER [start] returns — NOT from `postureFlow.value` (which races to
     * `Closed` during teardown via `sink.close()`) and NOT from `currentDiagSnapshot().posture`
     * (which is frozen at `Selecting` on the granted AAudio path).
     *
     * Null before [start] returns (session has not yet terminated).
     *
     * `@Volatile` because it is written on the pacing thread (inside [start]) and read from
     * the lifecycle manager's IO coroutine (inside [emitWaywardTelemetry]) after [start] returns.
     */
    @Volatile var terminalPosture: com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture? = null,
    /**
     * The decoder source this session plays from, when it can state why its stream ended; null otherwise. Read by [endedAtShapeChange].
     */
    private val decodeEndWitness: com.voxmachinaaudio.player.common.DecodeEndWitness? = null,
) {

    /** True when the session's decoder source ended where a decoded frame changed shape. */
    val endedAtShapeChange: Boolean get() = decodeEndWitness?.endedAtShapeChange == true

    /**
     * Session-state serialization mutex.
     *
     * Serializes the factory's COMMIT phase and the reconnect worker's sink-swap callback:
     * - **COMMIT** ([HereticalSessionFactory.createForPenitent]): held across
     *   [buildOutputChain]-at-realizedRateHz + narrowing-plan install + posture transition.
     *   (resampler born at realizedRateHz via buildOutputChain;
     *   [HotSwappableResamplerSource.offerTargetRate] is NOT called at first COMMIT.)
     *   Acquired via direct `withLock { … }` in the now-suspend factory context.
     * - **[swapSink]**: acquired by the lifecycle manager's [reconnectLaunchJob] coroutine
     *   before installing the new sink, ensuring no concurrent COMMIT or reconnect races with
     *   the posture/sink state mutation.
     *
     * The pacing loop (hot path) does NOT acquire this mutex — it reads sink state atomically
     * via [HereticalAAudioSink]'s `nativeHandle` volatile. No deadlock risk with the pacing
     * thread. COMMIT and the reconnect worker (swapSink) are the two holders; the
     * contract exists so neither introduces a lock ordering hazard.
     */
    internal val sessionStateMutex: Mutex = Mutex()

    internal companion object {
        private const val TAG = "HereticalAAudioStreamingSession"

        /** Frames per pacing chunk — mirrors [HereticalStreamingSession.CHUNK_FRAMES]. */
        internal const val CHUNK_FRAMES = HereticalStreamingSession.CHUNK_FRAMES

        private const val PAUSE_PARK_NS     = 100_000_000L // 100 ms — matches USB pacing loop
        private const val RECONNECT_PARK_NS =   5_000_000L //   5 ms — retry after Reconnecting
    }


    /**
     * Recovery-in-progress guard.
     *
     * Set to `true` by [signalReconnectOnce] BEFORE the reconnect signal is sent, so the flag
     * is true before [HereticalReconnectWorker.runReconnect] closes the old sink (step 3a).
     * The pacing loop reads this flag when it receives [WriteResult.Closed] — if `reconnecting`
     * is true the loop parks and continues instead of breaking (the old sink was closed by the
     * worker as part of recovery; the session should survive).
     *
     * Cleared to `false` by [swapSink] after the fresh sink is installed, so the pacing loop
     * resumes normal operation (reads the new sink, gets [WriteResult.Consumed]).
     *
     * On a FAILED recovery ([onReconnectFailed] → [stop]), [stopRequested] is set to true;
     * the pacing loop exits via the `while (!stopRequested …)` guard on the next park-and-wake
     * cycle — the `reconnecting=true` state is irrelevant at that point because `stopRequested`
     * dominates. No spin-forever risk.
     *
     * Thread discipline: written on the pacing thread ([signalReconnectOnce]) and on the
     * lifecycle manager's IO coroutine ([swapSink]). The `@Volatile` annotation ensures
     * cross-thread visibility without additional synchronization.
     */
    @Volatile internal var reconnecting: Boolean = false


    /**
     * Stable posture [StateFlow] exposed to the lifecycle manager's [postureObserverJob].
     *
     * The session owns this flow; it is NOT a delegate to the current sink's flow. Instead,
     * [swapSink] re-collects from the new sink's [HereticalAAudioSink.postureFlow] into this
     * flow so the lifecycle manager's single collector always receives posture updates regardless
     * of which sink is currently live.
     *
     * Seeded with [HereticalPosture.Selecting] at construction (the initial posture before
     * the factory COMMIT emits the first real posture). The factory calls
     * [HereticalAAudioSink.emitPosture] on the initial sink; [_stablePostureFlow] is populated
     * by the [_postureCollectionJob] that starts in [startPostureForwarding].
     *
     * Problem fixed: the old implementation returned `sink.postureFlow` directly. When [swapSink]
     * installed a new sink the postureObserverJob was still collecting from the OLD sink's flow,
     * which had emitted [HereticalPosture.Closed] at close time. The badge showed Closed even
     * after a successful reconnect. This stable flow breaks the direct coupling — the session
     * forwards from whichever sink is current.
     */
    private val _stablePostureFlow: MutableStateFlow<HereticalPosture> =
        MutableStateFlow(HereticalPosture.Selecting)

    /** Stable posture [StateFlow] across sink swaps — subscribe here, not to the sink's own flow. */
    val stablePostureFlow: StateFlow<HereticalPosture> = _stablePostureFlow.asStateFlow()

    /**
     * Active posture-forwarding job. Holds the coroutine that collects from the current sink's
     * [HereticalAAudioSink.postureFlow] and forwards values to [_stablePostureFlow].
     * Cancelled and relaunched by [swapSink] when a new sink is installed.
     *
     * **Teardown contract**: cancelled on every session teardown path — both in
     * [start]'s `finally` block and in [close] — so the forwarding coroutine does not
     * outlive the session and remain suspended in `sink.postureFlow.collect` forever.
     *
     * Null before [startPostureForwarding] is first called.
     */
    @Volatile private var _postureCollectionJob: Job? = null

    /**
     * Start forwarding posture values from [sinkForForwarding] into [_stablePostureFlow].
     *
     * Called once at the end of construction (forwarding from the initial sink) and again
     * inside [swapSink] after the new sink is installed (forwarding from the fresh sink).
     *
     * Must be called with a [CoroutineScope] that outlives the session. The lifecycle manager
     * provides its own [scope] for this purpose.
     *
     * The previous [_postureCollectionJob] (if any) is cancelled before the new one launches,
     * preventing duplicate collectors.
     */
    internal fun startPostureForwarding(scope: CoroutineScope, sinkForForwarding: HereticalAAudioSink) {
        _postureCollectionJob?.cancel()
        _postureCollectionJob = scope.launch(Dispatchers.IO) {
            sinkForForwarding.postureFlow.collect { posture ->
                _stablePostureFlow.value = posture
            }
        }
    }


    /**
     * Capacity-1 channel. The pacing loop calls [signalReconnectOnce] when it receives
     * [WriteResult.Reconnecting]; the lifecycle manager's reconnect-launch coroutine
     * [receive]s from it and launches [HereticalReconnectWorker.runReconnect].
     *
     * Capacity=1 ensures [trySend] is non-blocking even when the channel is already full
     * (a second [WriteResult.Reconnecting] before the first is consumed — the second is
     * silently dropped by [trySend] returning false). The [reconnectSignalledOnce] guard
     * prevents redundant sends in practice.
     */
    internal val reconnectSignal: Channel<Unit> = Channel(capacity = 1)

    /**
     * One-shot @Volatile guard preventing the pacing loop from sending more than one
     * reconnect signal per session. Once [signalReconnectOnce] sets this true, all
     * subsequent calls are no-ops — the lifecycle manager's reconnect observer owns the
     * recovery from that point forward.
     */
    @Volatile internal var reconnectSignalledOnce: Boolean = false
        private set

    /**
     * Returns the currently-live [HereticalAAudioSink] for this session.
     *
     * The lifecycle manager's reconnect-launch observer reads this to pass the live sink
     * to [HereticalReconnectWorker.runReconnect] (step 1: close the stale stream). The
     * @Volatile read on [sink] ensures the lifecycle thread sees the current value without
     * additional synchronization.
     */
    val currentSink: HereticalAAudioSink get() = sink

    /**
     * Called by the pacing loop on the first [WriteResult.Reconnecting] return from the
     * AAudio sink. Sets [reconnecting] to true BEFORE sending the signal so the flag is
     * visible to the pacing loop's Closed-result check before the worker closes the old sink.
     * Sends exactly one item to [reconnectSignal] via non-blocking [trySend];
     * the [reconnectSignalledOnce] guard prevents repeated sends across burst-by-burst
     * Reconnecting returns while the recovery worker is already running.
     *
     * Thread discipline: called on the pacing thread only. No synchronization needed for the
     * guard because only the pacing thread calls this method.
     */
    internal fun signalReconnectOnce() {
        if (!reconnectSignalledOnce) {
            reconnectSignalledOnce = true
            // Set reconnecting BEFORE sending the signal so the flag is true before
            // HereticalReconnectWorker.runReconnect closes the old sink (step 3a).
            // The pacing loop checks this flag when it receives WriteResult.Closed —
            // if true, it parks and continues rather than breaking out of the session.
            reconnecting = true
            reconnectSignal.trySend(Unit)
            Log.d(TAG, "signalReconnectOnce: reconnecting=true; reconnect signal sent")
        }
    }

    /**
     * Install [newSink] as the live sink for the pacing loop.
     *
     * Called by the lifecycle manager's [reconnectLaunchJob] coroutine under [sessionStateMutex]
     * after the reconnect worker has successfully opened and started a fresh sink.
     * The @Volatile write on [sink] ensures the pacing thread sees the new reference on its
     * next iteration without requiring an additional barrier.
     *
     * After the swap:
     * - [reconnectSignalledOnce] is reset to false so a subsequent disconnect on the new sink
     *   can trigger a fresh recovery cycle.
     * - [reconnecting] is cleared to false so the pacing loop (which was parked on Closed)
     *   stops surviving-the-close and resumes with [WriteResult.Consumed] from the new sink.
     * - Posture forwarding is relaunched on [scope] from [newSink]'s flow so [stablePostureFlow]
     *   reflects the fresh sink's posture (e.g. [HereticalPosture.PenitentGranted]) rather than
     *   the closed old sink's [HereticalPosture.Closed].
     *
     * Guard: if [stopRequested] is already true (the session was torn down concurrently), the
     * new sink is closed immediately to release the native handle, and the swap is skipped.
     *
     * Must be called under [sessionStateMutex] (same lock as COMMIT) to prevent concurrent
     * mutations from the factory and the reconnect worker racing on the sink reference.
     *
     * @param scope The [CoroutineScope] used to launch the new posture-forwarding job.
     *   Must be the same scope passed to [startPostureForwarding] at session launch.
     *
     * ## Rate-vs-bpf note (out-of-scope)
     *
     * This method validates that the reconnected sink's realized bpf matches [bytesPerFrame].
     * It does **not** revalidate the realized sample rate. The COMMIT-built resampler's
     * `outputRateHz` is the realized rate at first open; if a reconnect realizes a **different**
     * rate at the same bpf (same integer depth but different rate), the resampler's target
     * would be stale. This is out-of-scope: only the at-first-open matrix is handled.
     * A change that rereads the realized rate on reconnect would need to rebuild or retarget
     * the output chain here. Until then: bpf-equality is a necessary but not sufficient geometry
     * witness across reconnect.
     */
    @JvmName("swapSink")
    internal fun swapSink(newSink: HereticalAAudioSink, scope: CoroutineScope) {
        // Guard: if the session is already stopped (stopRequested=true), do NOT install
        // the new sink into a dead session — release the native handle immediately.
        if (stopRequested) {
            Log.w(TAG, "swapSink: stopRequested=true — session torn down during recovery; " +
                "closing fresh sink to release native handle")
            try { newSink.close() } catch (_: Throwable) {}
            return
        }

        // Validate that the reconnect sink's realized format matches the session's
        // bytesPerFrame contract. If the HAL reconnects at a different format (e.g. format downgrade
        // from I24_PACKED→I16 across a hot-plug cycle), the pacing loop's byteBuf sizing and ring
        // geometry become wrong — continued writes would corrupt the SPSC ring.
        //
        // Derive realized bpf from the open sink's format via the SHARED source of truth
        // bytesPerSampleForAAudioFormat (top-level in ResolvePassthroughSource.kt — the same
        // function HereticalAAudioSink.open() uses, so the two cannot drift). The channel count
        // is always 2 on the heretical path.
        val reconnectFmt = newSink.getFormat()
        val reconnectBpf = 2 * bytesPerSampleForAAudioFormat(reconnectFmt)
        if (reconnectBpf != bytesPerFrame) {
            Log.e(TAG, "swapSink: format geometry mismatch — reconnect sink fmt=$reconnectFmt " +
                "reconnectBpf=$reconnectBpf != sessionBpf=$bytesPerFrame; " +
                "closing fresh sink and terminating the session (lifecycle manager handles fallback)")
            try { newSink.close() } catch (_: Throwable) {}
            // A geometry-incompatible reconnect cannot be served on this session. Terminate the
            // session (stopRequested ends the pacing loop on its next iteration); the lifecycle
            // manager observes the terminated session and routes the user to the AudioTrack fallback.
            stopRequested = true
            return
        }

        sink = newSink
        reconnectSignalledOnce = false
        reconnecting = false  // clears the pacing loop's survival park on next iteration
        // Relaunch posture forwarding on the new sink so stablePostureFlow receives
        // the PenitentGranted (or subsequent) emissions from the fresh sink.
        startPostureForwarding(scope, newSink)
        Log.d(TAG, "swapSink: new sink installed; reconnecting=false; reconnectSignalledOnce reset; " +
            "posture forwarding relaunched on fresh sink; reconnectBpf=$reconnectBpf")
    }


    private val _state = MutableStateFlow<SessionState>(SessionState.IDLE)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    @Volatile private var stopRequested  = false
    @Volatile private var pauseRequested = false

    /**
     * ABORT exit bucket.
     *
     * Set to true when the pacing loop receives an unexpected [WriteResult.Closed] with
     * [reconnecting]==false and [stopRequested]==false.  This is an abnormal stream-gone
     * condition that must NOT route to COMPLETED→drain: draining on stale
     * or partial content is incorrect.  Classified as discard (skip drain, exit immediately).
     *
     * Written only on the pacing thread; read in the outcome-determination block on the
     * same thread — no cross-thread access, no @Volatile needed.
     */
    private var abortedUnexpectedly: Boolean = false

    /**
     * Defensive guard: in-session seek without ring flush is PROHIBITED.
     *
     * Today seek = teardown+recreate (ring is flushed by
     * [close]'s Step 4 memset at aaudio_sink.cpp).  There is **no current call path**
     * that reaches this guard with [seekInProgress]=true — a live in-session-seek path
     * does not exist on the penitent AAudio route.  This guard is present as a
     * **defensive/future-proofing barrier**: if an in-session-seek path is ever added to
     * the penitent route, it will immediately `check`-fail here rather than silently
     * replaying up to 150 ms of stale ring content to the DAC.
     *
     * This is NOT a currently-wired enforcement of an active constraint — it is an
     * explicit structural tripwire for a scenario that does not yet exist.  Passing
     * [seekInProgress]=false (the current universal case) is a zero-cost no-op.
     */
    internal fun checkNoInSessionSeek(seekInProgress: Boolean) {
        check(!seekInProgress) {
            "PROHIBITED: in-session seek without ring flush on the penitent AAudio path. " +
                "Seek must be implemented as teardown+recreate (the ring has no flush path " +
                "outside close() — a live seek would replay up to 150 ms of stale content). " +
                "§XII BREAK-3 / Rite of the Fed Ring Gate 2."
        }
    }

    private var outcome: SessionOutcome? = null

    /** Set when a cut stream ended the session. */
    private var cutMessage: String? = null

    /**
     * Pacing-loop output-frame counter. Monotonically incremented by the pacing thread;
     * read cross-thread by [playbackHeadPositionFrames] from the lifecycle manager.
     *
     * Unit: **output-rate frames** written to the SPSC ring. Combined with [seekBaseFrames]
     * (also output-domain — per factory comment "seekBaseFrames stays output-domain") to
     * produce the absolute track position in output frames, mirroring
     * [HereticalStreamingSession.playbackHeadPositionFrames] exactly.
     *
     * 0L before [start] executes any pacing-loop iteration.
     */
    @Volatile private var _framesWritten: Long = 0L

    /**
     * Current playback head position in output-domain frames, including the seek base.
     *
     * Mirrors [HereticalStreamingSession.playbackHeadPositionFrames]:
     * ```
     * position = seekBaseFrames + framesWrittenToRing
     * ```
     * Both quantities are in output-rate frames ([sampleRateHz]). When a resampler is
     * active (e.g. 44.1 kHz source → 48 kHz output), [_framesWritten] counts 48 kHz
     * output frames — no additional rate conversion is needed because [seekBaseFrames]
     * is also output-domain (the factory applies [HereticalSeekMath.outputToSource]
     * internally before the seek, keeping the reported position in the output frame space
     * that the seek bar and mini-flip consume).
     *
     * Thread-safe: [_framesWritten] is [@Volatile]; read is a single load (no torn read
     * on 64-bit JVM; safe to read from the lifecycle-manager thread).
     */
    val playbackHeadPositionFrames: Long
        get() = seekBaseFrames + _framesWritten

    /**
     * Run the pacing loop. Executes synchronously on the calling thread until a terminal state.
     *
     * Elevates thread priority to [Process.THREAD_PRIORITY_URGENT_AUDIO], then runs the
     * appropriate arm. The sink is already open + started by the factory FSM at COMMIT time;
     * the pacing loop starts writing immediately without a second open/start call.
     */
    fun start() {
        // Fourth-corner impossibility guard.
        check(!(!readFloat && writeFloat)) {
            "impossible pacing-loop arm: readFloat=$readFloat writeFloat=$writeFloat — " +
                "integer source cannot reach float sink without widen-at-decode (forces readFloat=true)"
        }
        check(readFloat || byteSource != null) { "readFloat=false requires a non-null byteSource" }
        check(!readFloat || floatSource != null) { "readFloat=true requires a non-null floatSource" }
        check(!readFloat || writeFloat || narrowingPlan != null) {
            "Arm 2 (readFloat=true, writeFloat=false) requires a non-null narrowingPlan"
        }

        // Per-iteration chunk size: read in CHUNK_FRAMES-scale chunks (not burst-sized sips) so the
        // producer can run ahead and fill the deep ring; back-pressure is preserved — writeFloat
        // blocks when the ring is full, so the producer parks rather than over-writing. Spike-proven.
        val chunkFrames = CHUNK_FRAMES

        // Pre-allocate buffers once — zero per-iteration allocation on the hot path.
        // Arm 2 uses inputSampleCount to convey the valid region of floatBuf to packInto,
        // eliminating the floatBuf.copyOf(sampleCount) that previously allocated on short reads.
        val floatBuf  = if (readFloat) FloatArray(chunkFrames * 2) else FloatArray(0) // stereo
        val packedBuf = if (readFloat && !writeFloat && narrowingPlan != null)
                            ByteArray(chunkFrames * bytesPerFrame)
                        else ByteArray(0)
        val byteBuf   = if (!readFloat) ByteArray(chunkFrames * bytesPerFrame) else ByteArray(0)
        // Partial-frame carry buffer for Arm 0.
        // For I24_PACKED (6-byte stereo frames) or I32 (8-byte stereo frames), a decoder read at
        // EOF/seek seam may return a byte count that is not a multiple of bytesPerFrame. Without
        // alignment, the loop integer-divides bytesRead/bytesPerFrame and drops the remainder —
        // those bytes are silently discarded, causing sample drift (frames off by partial-frame).
        //
        // The carry buffer retains remainder bytes across loop iterations so they are prepended to
        // the next read. A remainder can only accumulate if the decoder returns non-frame-aligned
        // data; under normal operation the carry stays empty.
        //
        // Design: carryBuf is sized at bytesPerFrame - 1 (max possible remainder).
        // carryLen tracks how many bytes are currently staged. On each Arm 0 iteration:
        //   1. If carryLen > 0, copy carryBuf[0..carryLen] into byteBuf[0..carryLen],
        //      then call byteSource.read into byteBuf[carryLen..], requesting
        //      (maxBytes - carryLen) bytes (so total buffer fill is at most maxBytes).
        //   2. Compute fullBytes = carryLen + bytesRead; then frameAligned = fullBytes - (fullBytes % bytesPerFrame).
        //   3. Write byteBuf[0..frameAligned] to the sink.
        //   4. Store any trailing bytes (fullBytes - frameAligned) into carryBuf; update carryLen.
        //
        // S16_LE: bytesPerFrame = 4 — max carry = 3 bytes (rare in practice; most decoders align).
        // I24_PACKED: bytesPerFrame = 6 — max carry = 5 bytes.
        // bytesPerFrame = 8 — max carry = 7 bytes.
        val carryBuf  = if (!readFloat && bytesPerFrame > 0) ByteArray(bytesPerFrame - 1) else ByteArray(0)
        var carryLen  = 0

        // _framesWritten is the class-level @Volatile field — reset to 0 at start() entry so
        // a second call (which is contractually forbidden, but guard defensively) does not carry
        // over a stale value. The pacing loop increments it; the lifecycle manager reads it via
        // playbackHeadPositionFrames across threads.
        _framesWritten = 0L

        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            Log.i(
                TAG,
                "start: arm=(readFloat=$readFloat, writeFloat=$writeFloat) " +
                    "narrowingPlan=$narrowingPlan framesPerBurst=$framesPerBurst " +
                    "chunkFrames=$chunkFrames bytesPerFrame=$bytesPerFrame targetFrames=$targetFrames",
            )

            check(_state.compareAndSet(SessionState.IDLE, SessionState.STREAMING)) {
                "start() called from non-IDLE state: ${_state.value}"
            }

            // targetFrames bounds the CONTENT (a misreported duration cannot run on) until the chain's upstream has ended; after
            // that the loop runs to the outer source's own end (room decay, resampler overflow and flush), never a margin added here.
            while (!stopRequested && (_framesWritten < targetFrames || chainContentEnded())) {

                // ── Top-of-loop reconnect park ──────────────────────────────────
                // During the recovery window (reconnecting=true) the loop must NOT advance the
                // source. The worker closes the old sink (step 3a) and opens a fresh one before
                // clearing reconnecting=false via swapSink. Any source read issued while
                // reconnecting=true would advance the decoder by the reconnect duration
                // (~100-700ms × chunk rate = ~20-140 chunks), causing an audible forward skip
                // on resume.
                //
                // Park here BEFORE the source read so the decoder position is frozen.
                // The existing WriteResult.Closed/Reconnecting survival branches below are
                // belt-and-suspenders for the single in-flight chunk that was already read at
                // the moment the disconnect was detected; those branches do NOT prevent the
                // multi-chunk source advance — only this top-of-loop guard does.
                //
                // After swapSink clears reconnecting=false, the loop reads a fresh chunk from
                // the correct (un-advanced) position. stopRequested still exits promptly: the
                // while-guard is re-evaluated on every iteration (5ms park is bounded and
                // re-checks stopRequested on re-entry).
                if (reconnecting) {
                    LockSupport.parkNanos(RECONNECT_PARK_NS)
                    continue
                }

                // ── End-of-source check (byte path only; float path uses read-return <= 0) ──
                if (!readFloat && byteSource!!.isExhausted) break

                if (pauseRequested) {
                    if (_state.value == SessionState.STREAMING) {
                        _state.value = SessionState.PAUSED
                        sink.pause()
                    }
                    LockSupport.parkNanos(PAUSE_PARK_NS)
                    continue
                }
                if (_state.value == SessionState.PAUSED) {
                    _state.value = SessionState.STREAMING
                    sink.start()
                }

                val remainingFrames = targetFrames - _framesWritten
                // Past the content bound only the tail is read; the loop ends on the outer source's exhaustion or a zero read.
                val framesToProcess = if (remainingFrames > 0) minOf(chunkFrames.toLong(), remainingFrames).toInt() else chunkFrames

                val framesThisChunk: Long

                when {
                    // ── Arm 1: float read → float write ─────────────────────────────────────
                    readFloat && writeFloat -> {
                        val floatsRead = floatSource!!.readInterleaved(floatBuf, framesToProcess)
                        if (floatsRead <= 0) break

                        val result = sink.writeFloat(floatBuf, floatsRead)
                        when (result) {
                            is WriteResult.Consumed  -> { /* continue */ }
                            WriteResult.Closed       -> {
                                // If reconnecting=true, the worker closed the old sink as
                                // step 3a of recovery — park and continue so the session survives
                                // the open+start window and resumes on the swapped sink.
                                // Only break (exit session) when reconnecting=false.
                                //
                                // ABORT bucket: a Closed with
                                // reconnecting==false AND stopRequested==false is an unexpected
                                // stream-gone condition — NOT a genuine EOF. Set abortedUnexpectedly
                                // so the outcome classifier skips the EOF-drain.
                                if (reconnecting) { LockSupport.parkNanos(RECONNECT_PARK_NS); continue }
                                if (!stopRequested) { abortedUnexpectedly = true }
                                break
                            }
                            WriteResult.Reconnecting -> { signalReconnectOnce(); LockSupport.parkNanos(RECONNECT_PARK_NS); continue }
                            is WriteResult.Error     -> error("AAudio writeFloat error code=${result.code}")
                        }
                        framesThisChunk = floatsRead.toLong()
                    }

                    // ── Arm 2 (third arm): float read → packer → byte write ──────────────────
                    readFloat /* && !writeFloat */ -> {
                        val floatsRead = floatSource!!.readInterleaved(floatBuf, framesToProcess)
                        if (floatsRead <= 0) break

                        // Stereo samples = frames × 2.  Pass inputSampleCount to packInto so
                        // it processes only the valid region of floatBuf — no copyOf needed.
                        val sampleCount = floatsRead * 2

                        val packed = HereticalPcmPacker.packInto(
                            input            = floatBuf,
                            inputSampleCount = sampleCount,
                            spec             = narrowingPlan!!.targetSpec,
                            output           = packedBuf,
                            ditherMode       = narrowingPlan.ditherMode,
                            clipLedger       = clipLedger,
                        )

                        // The Arm-2 byte-geometry witness in
                        // HereticalSessionFactory.createForPenitent asserts that
                        // narrowingPlan.targetSpec.bytesPerFrame() == realizedBpf == bytesPerFrame
                        // at COMMIT, before this session is constructed. That witness is the
                        // pre-condition that makes this multiply safe: packerBpf == bytesPerFrame,
                        // so byteCount is exactly the bytes the packer wrote.
                        val byteCount = packed.frameCount * bytesPerFrame
                        val result = sink.writeBytes(packedBuf, 0, byteCount)
                        when (result) {
                            is WriteResult.Consumed  -> { /* continue */ }
                            WriteResult.Closed       -> {
                                // Same survival contract as Arm 1 — park if reconnecting.
                                // ABORT bucket: unexpected Closed → mark abort, skip drain.
                                if (reconnecting) { LockSupport.parkNanos(RECONNECT_PARK_NS); continue }
                                if (!stopRequested) { abortedUnexpectedly = true }
                                break
                            }
                            WriteResult.Reconnecting -> { signalReconnectOnce(); LockSupport.parkNanos(RECONNECT_PARK_NS); continue }
                            is WriteResult.Error     -> error("AAudio writeBytes (Arm 2) error code=${result.code}")
                        }
                        framesThisChunk = floatsRead.toLong()
                    }

                    // ── Arm 0: integer byte read → byte write ────────────────────────────────
                    else /* !readFloat && !writeFloat */ -> {
                        val maxBytes  = framesToProcess * bytesPerFrame

                        // Prepend any carry bytes from the previous iteration so
                        // partial frames at EOF/seek seams do not cause sample drift.
                        // carryLen is normally 0; it becomes non-zero only when a decoder read
                        // returns a byte count that is not a multiple of bytesPerFrame.
                        if (carryLen > 0) {
                            // Shift carry bytes into the head of byteBuf before the live read.
                            System.arraycopy(carryBuf, 0, byteBuf, 0, carryLen)
                        }
                        val freshLimit = maxBytes - carryLen
                        val bytesRead  = byteSource!!.read(byteBuf, carryLen, freshLimit)
                        if (bytesRead <= 0 && carryLen == 0) break

                        // Carry split via the pure seam [computeCarryStep] (tests exercise
                        // the real arithmetic). bytesRead may be -1/0 only when carry is non-zero;
                        // computeCarryStep treats that as 0 fresh bytes.
                        val step = computeCarryStep(carryLen, bytesRead, bytesPerFrame)
                        val frameAligned = step.frameAligned

                        // Update carry: stash the trailing non-frame-aligned bytes for next iter.
                        if (step.newCarryLen > 0) {
                            System.arraycopy(byteBuf, frameAligned, carryBuf, 0, step.newCarryLen)
                        }
                        carryLen = step.newCarryLen

                        if (frameAligned <= 0) {
                            // No complete frame yet — accumulate carry and advance the loop.
                            framesThisChunk = 0L
                        } else {
                            val result = sink.writeBytes(byteBuf, 0, frameAligned)
                            when (result) {
                                is WriteResult.Consumed  -> { /* continue */ }
                                WriteResult.Closed       -> {
                                    // Same survival contract as Arm 1/2 — park if reconnecting.
                                    // ABORT bucket: unexpected Closed → mark abort, skip drain.
                                    if (reconnecting) { LockSupport.parkNanos(RECONNECT_PARK_NS); continue }
                                    if (!stopRequested) { abortedUnexpectedly = true }
                                    break
                                }
                                WriteResult.Reconnecting -> { signalReconnectOnce(); LockSupport.parkNanos(RECONNECT_PARK_NS); continue }
                                is WriteResult.Error     -> error("AAudio writeBytes (Arm 0) error code=${result.code}")
                            }
                            framesThisChunk = (frameAligned / bytesPerFrame).toLong()
                        }
                    }
                }

                _framesWritten += framesThisChunk
            }

            // Exit classifier:
            // stopRequested is checked FIRST unconditionally — a user-stop that also
            // happened to hit a Closed seam must still be classified as CANCELLED (discard).
            // abortedUnexpectedly is checked second — unexpected stream-gone must NOT
            // route to COMPLETED→drain (stale/partial content would be fed into the
            // drain window, corrupting end-of-track integrity).
            // Only the residual case (genuine decoder EOS, producer loop exited normally)
            // is COMPLETED → drain fires.
            outcome = when {
                stopRequested        -> SessionOutcome.CANCELLED
                abortedUnexpectedly  -> SessionOutcome.CANCELLED
                else                 -> SessionOutcome.COMPLETED
            }
            // Capture terminalPosture at outcome-determination, BEFORE the
            // finally block calls sink.stop()/sink.close() which emits HereticalPosture.Closed.
            // Read from stablePostureFlow (the session's own MutableStateFlow, forwarded from
            // the current sink) — NOT from sink.postureFlow.value (raw sink internal flow) and
            // NOT from currentDiagSnapshot().posture (frozen at Selecting on the granted AAudio
            // path). Error-path stays null (exception-terminated → no row).
            terminalPosture = _stablePostureFlow.value

        } catch (e: Exception) {
            Log.e(TAG, "start: session error", e)
            outcome = SessionOutcome.ERROR
            cutMessage = (e as? StreamCutException)?.message
        } finally {
            // Close the reconnect signal channel so the lifecycle manager's
            // reconnect-launch coroutine (which is receiving from it) unblocks and exits.
            reconnectSignal.close()
            // Cancel the posture-forwarding job so it does not remain suspended in
            // sink.postureFlow.collect after the session ends (coroutine leak).
            _postureCollectionJob?.cancel()
            _postureCollectionJob = null
            // EOF-drain: drain the deep SPSC ring before stopping the AAudio stream.
            // Fires on a genuine end (outcome==COMPLETED) and on a cut stream, so everything decoded before the cut is
            // heard. User stop, seek, abort and every other error skip it: stale ring content is discarded immediately.
            // drainToEmpty blocks until ring is empty OR kEofDrainTimeoutMs (300ms) elapses.
            // drainToEmpty does NOT feed silence — it only waits — so
            // framesOfferedToRing_ is never advanced and the Running watchdog is never tripped.
            if (outcome == SessionOutcome.COMPLETED || cutMessage != null) {
                try { sink.drainToEmpty(HereticalAAudioSink.EOF_DRAIN_TIMEOUT_MS) }
                catch (t: Throwable) { Log.w(TAG, "drainToEmpty() threw", t) }
            }
            try { sink.stop()  } catch (t: Throwable) { Log.w(TAG, "sink.stop() threw", t) }
            try { sink.close() } catch (t: Throwable) { Log.w(TAG, "sink.close() threw", t) }
            if (readFloat) {
                try { floatSource?.close() } catch (t: Throwable) { Log.w(TAG, "floatSource.close() threw", t) }
            } else {
                try { byteSource?.close()  } catch (t: Throwable) { Log.w(TAG, "byteSource.close() threw", t) }
            }
            // Close the resampler's unowned inner chain (DSP → decode).
            // HotSwappableResamplerSource.close() is a deliberate no-op on its inner;
            // this session owns its teardown (mirrors HereticalStreamingSession.sessionSource).
            try { sessionSource?.close() } catch (t: Throwable) { Log.w(TAG, "sessionSource.close() threw", t) }
            try {
                if (wakeLock?.isHeld == true) wakeLock.release()
            } catch (t: Throwable) { Log.w(TAG, "wakeLock.release() threw", t) }

            val terminal = outcome ?: SessionOutcome.CANCELLED
            outcome = terminal
            _state.value = when (terminal) {
                SessionOutcome.COMPLETED -> SessionState.COMPLETED
                SessionOutcome.CANCELLED -> SessionState.CANCELLED
                SessionOutcome.ERROR     -> SessionState.ERROR
            }

            Log.d(TAG, "start: ended — outcome=$terminal framesWritten=$_framesWritten/$targetFrames")
        }
    }

    /**
     * The DSP chain's upstream content has ended; false with no chain (a pass-through). Once true the loop is no longer bound by
     * targetFrames: it runs on to the outer source's end so the room's decay and any resampler's overflow and flush are written.
     */
    private fun chainContentEnded(): Boolean = (sessionSource as? HereticalDspChainSource)?.contentEnded == true

    /** Signal the session to stop. Idempotent. */
    fun stop() {
        stopRequested  = true
        pauseRequested = false
    }

    /**
     * Close the session and release all native resources without running the pacing loop.
     *
     * Required for the [HereticalSessionFactory.CreateResult.SuccessAAudio] lifecycle: when the
     * factory returns [CreateResult.SuccessAAudio] but [start] is never called (e.g., the queue
     * worker receives the result but the track is cancelled before playback begins), the native
     * EXCLUSIVE handle would leak until GC without this method, because [start]'s `finally`
     * teardown never executes.
     *
     * Closes [sink] (releases the native EXCLUSIVE handle via [HereticalAAudioSink.close]) and
     * then closes the source chain ([floatSource] or [byteSource]), matching the teardown sequence
     * in [start]'s `finally` block. Safe to call before, instead of, or after [stop]; idempotent
     * with respect to [HereticalAAudioSink.close]'s own idempotency guarantee.
     *
     * **Must NOT be called while [start] is running** — the pacing loop owns the sink/source
     * lifecycle during its execution. [close] is only for the case where [start] was never called.
     */
    fun close() {
        reconnectSignal.close()
        // Cancel the posture-forwarding job on this teardown path as well so the
        // coroutine does not remain suspended in sink.postureFlow.collect after the session ends.
        _postureCollectionJob?.cancel()
        _postureCollectionJob = null
        try { sink.stop()  } catch (t: Throwable) { Log.w(TAG, "close(): sink.stop() threw", t) }
        try { sink.close() } catch (t: Throwable) { Log.w(TAG, "close(): sink.close() threw", t) }
        if (readFloat) {
            try { floatSource?.close() } catch (t: Throwable) { Log.w(TAG, "close(): floatSource.close() threw", t) }
        } else {
            try { byteSource?.close()  } catch (t: Throwable) { Log.w(TAG, "close(): byteSource.close() threw", t) }
        }
        // Close the resampler's unowned inner chain (DSP → decode).
        // HotSwappableResamplerSource.close() is a deliberate no-op on its inner;
        // this session owns its teardown (mirrors HereticalStreamingSession.sessionSource).
        try { sessionSource?.close() } catch (t: Throwable) { Log.w(TAG, "close(): sessionSource.close() threw", t) }
        try {
            if (wakeLock?.isHeld == true) wakeLock.release()
        } catch (t: Throwable) { Log.w(TAG, "close(): wakeLock.release() threw", t) }
        Log.d(TAG, "close(): native resources released (start() was never called)")
    }

    /**
     * True once the session has reached a terminal [SessionState].
     *
     * Mirrors [HereticalStreamingSession.isTerminal] — used by the lifecycle manager's
     * snapshot-poll loop to detect when the session has ended.
     */
    val isTerminal: Boolean get() = _state.value.isTerminal

    /**
     * Terminal error message, or null when the session ended cleanly.
     * Mirrors [HereticalStreamingSession.lastError].
     *
     * A cut stream carries its own sentence; every other error is `"AAudio session error"`.
     * Specific error diagnostics (e.g. the native error code from the pacing-loop exit path)
     * are a carry for a future gate that surfaces the pacing-loop's last [WriteResult] failure.
     */
    fun lastError(): String? = if (outcome == SessionOutcome.ERROR) cutMessage ?: "AAudio session error" else null

    /**
     * Diagnostic snapshot — mirrors [HereticalStreamingSession.currentDiagSnapshot].
     * No codec-shift history on the AAudio path; returns [diagnosticSnapshot] directly.
     */
    fun currentDiagSnapshot(): HereticalDiagnosticsSnapshot = diagnosticSnapshot

    /**
     * Stable posture [StateFlow] across sink swaps.
     *
     * Returns [stablePostureFlow] — the session's own [MutableStateFlow] that is populated
     * by [startPostureForwarding] from whichever sink is currently live.
     *
     * This replaces the old `get() = sink.postureFlow` delegation, which captured the INITIAL
     * sink's flow at the `postureObserverJob`'s collect call site. After a [swapSink], the
     * new sink's [HereticalAAudioSink.emitPosture] (e.g. PenitentGranted) landed on the NEW
     * sink's internal flow — but the observer was still listening to the OLD sink's flow
     * (which emitted Closed at close time). The badge showed Closed even after a successful
     * reconnect.
     *
     * Now: [startPostureForwarding] collects from `newSink.postureFlow → _stablePostureFlow`
     * on each swap. The lifecycle manager's [postureObserverJob] collects from this stable
     * flow exactly once and never needs relaunching.
     */
    val postureFlow: StateFlow<HereticalPosture> get() = stablePostureFlow

    /** Pause the audio-write loop. The sink's pause() is applied on the pacing thread. */
    fun pause() { pauseRequested = true }

    /**
     * Resume from paused state. The sink's start() is called on the next pacing-loop iteration
     * (not here — pacing thread is the only thread that calls start/pause on the sink).
     */
    fun resume() { pauseRequested = false }

    /**
     * Push fresh [GainState] to the float-domain gain stage.
     * Thread-safe: delegates to [HereticalGainStage.updateGainState] via [AtomicReference].
     * No-op when [gainStage] is null.
     */
    fun updateGain(gainState: GainState) {
        gainStage?.updateGainState(gainState)
    }
}
