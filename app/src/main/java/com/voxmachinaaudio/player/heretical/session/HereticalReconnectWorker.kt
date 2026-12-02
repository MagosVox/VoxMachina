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

// Disconnect recovery worker
// Zero engine.* or audio.* imports (charter.H1).
package com.voxmachinaaudio.player.heretical.session

import android.util.Log
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Disconnect recovery worker for the PENITENT AAudio EXCLUSIVE path.
 *
 * Called when the AAudio data callback or the silent-MMAP watchdog fires a disconnect signal.
 * Recovery is single-entry by construction: the pacing
 * thread's [HereticalAAudioStreamingSession.signalReconnectOnce] fires exactly one signal per
 * cycle (the `reconnectSignalledOnce` guard), the `reconnectSignal` channel is capacity-1, and a
 * single sequential `reconnectLaunchJob` consumes it — so [runReconnect] is invoked exactly once
 * per disconnect, never concurrently. The worker does NOT CAS the native reconnect flag: the
 * errorCallback / watchdog already CAS `reconnectInFlight_` to win the signal slot and wake the
 * producer, so a worker CAS would always fail and abort the reconnect.
 *
 * ## Recovery protocol
 *
 * 1. **Enter** — invoked once per disconnect cycle by the signal layer (no worker-side CAS).
 * 2. **BT / UsbShared short-circuit** — these routes are structurally ineligible for
 *    EXCLUSIVE. If the route is BT or UsbShared, the worker falls through to AudioTrack
 *    immediately (no retry loop).
 *    2b. **WiredHeadset absent short-circuit** — if the route is [HereticalRouteSelection.WiredHeadset]
 *    and [wiredConnectedFn] returns `false`, the device has been physically removed. Attempting
 *    the retry loop would waste the full ~2.9 s window before reaching [HereticalPosture.PenitentDenied].
 *    Short-circuit immediately: emit [HereticalPosture.PenitentDenied(DEVICE_NOT_CONNECTED, MID_SESSION)]
 *    and invoke [onReconnectFailed]. Defense-in-depth: the COMMON ordering is disconnect-event →
 *    AAudio-error-callback (in that order), so [wiredConnectedFn] is already false when Step 2b
 *    runs. Fix A's 5 s bounded join covers the rarer inverse ordering where the error callback
 *    fires before [onAudioDevicesRemoved] flips [wiredConnected]. Even in that window, if the
 *    short-circuit is bypassed by a stale read, Fix A's 5 s bound still covers the full worst-case
 *    3-attempt window (~2.9 s) with margin — the teardown proceeds regardless.
 * 3. **3-attempt loop** — at each attempt:
 *    a. Close the current sink (releases native handle, wakes pacing sem_post, flushes ring).
 *    b. Open a fresh [HereticalAAudioSink] on the same device with the same parameters.
 *    c. Start the new sink and wait for STARTED confirmation (500 ms timeout).
 *    d. On success: emit [HereticalPosture.PenitentGranted], install the new sink in the
 *       session's `currentSink` reference, and return.
 *    e. On failure: 100 ms backoff, then retry.
 * 4. **No rate re-offer** — the fresh sink opens with the SAME requested parameters, so its
 *    realized rate equals the pre-disconnect rate. The worker does NOT call
 *    [HotSwappableResamplerSource.offerTargetRate]: the resampler keeps its construction-time target
 *    across the swap. No offer is posted at COMMIT — the
 *    resampler is born at the realized rate via buildOutputChain — so [pendingTargetRateRef] is
 *    already null at reconnect regardless.
 * 5. **Fallback** — after 3 failed attempts, close the sink permanently and emit
 *    [HereticalPosture.PenitentDenied] to signal the session to terminate.
 *
 * ## Thread discipline
 *
 * [runReconnect] must be called on a dedicated background dispatcher (not the pacing thread).
 * Use [Dispatchers.IO] or a single-thread coroutine dispatcher owned by the lifecycle manager.
 *
 * ## Boundary
 *
 * The worker is defined here (infrastructure). The launch point (lifecycle manager wiring +
 * callback registration on [HereticalAAudioSink.postureFlow]) is outside this class's scope.
 * The pacing-loop's [WriteResult.Reconnecting] handling parks the pacing thread
 * ([LockSupport.parkNanos]) while the worker runs.
 *
 * Zero [engine.*] / [audio.*] imports (charter.H1).
 */
internal object HereticalReconnectWorker {

    private const val TAG = "HereticalReconnectWorker"

    /**
     * Maximum reconnect attempts before falling back to AudioTrack (emitting PenitentDenied).
     */
    const val MAX_ATTEMPTS = 3

    /**
     * Backoff between reconnect attempts in milliseconds.
     * Matches the 100 ms USB re-enumeration stabilization window.
     */
    const val BACKOFF_MS = 100L

    /**
     * Run the disconnect recovery protocol.
     *
     * @param sink The current [HereticalAAudioSink] that issued the disconnect signal.
     * @param route The active [HereticalRouteSelection] — BT/UsbShared routes short-circuit
     *   to immediate PenitentDenied without attempting EXCLUSIVE reconnect. WiredHeadset
     *   short-circuits when [wiredConnectedFn] returns false (device has been unplugged).
     * @param requestedSampleRateHz Sample rate to use for the new sink (matches current session).
     * @param requestedFormat AAudio format constant for the new sink (matches current session).
     * @param deviceId AudioDeviceInfo.getId() of the target device (matches current session).
     * @param sourceFormat The track's source format — threaded in so the post-reconnect
     *   [HereticalPosture.PenitentGranted] emission carries a truthful [Transformation].
     * @param dspActive True when DSP is structurally engaged — used together with [sourceFormat]
     *   and [requestedFormat] by [SinkSelector.computeReconnectTransformation] to derive the
     *   post-reconnect modifier badge word (DSP / RESAMPLE / REPACK / null).
     * @param wiredConnectedFn Lambda returning true when the wired output device is still
     *   physically connected. Injected by the lifecycle/service layer (wired to
     *   [com.voxmachinaaudio.player.bt.BtRouteRepository.wiredConnected].value) so
     *   that [HereticalReconnectWorker] never imports engine.* or bt.* directly (charter.H1).
     *   Only consulted when [route] is [HereticalRouteSelection.WiredHeadset]; ignored otherwise.
     *   NOTE: a race exists where the AAudio error callback fires before
     *   [onAudioDevicesRemoved] flips [wiredConnected] — this short-circuit therefore fires on
     *   the COMMON ordering (remove → callback); Fix A (bounded join) covers the rarer inverse
     *   ordering. B must be correct-or-absent, never a substitute for A.
     *   Even if the short-circuit is bypassed by the stale-read window, Fix A's 5 s bound covers
     *   the full worst-case 3-attempt window (3 × ~900 ms open + 2 × 100 ms backoff ≈ 2.9 s)
     *   with margin — teardown proceeds after the timeout regardless of whether the worker
     *   completes; the orphaned native open self-closes on its IO thread (idempotent, leak-safe).
     * @param onNewSinkReady **Suspend** callback invoked with the new [HereticalAAudioSink] on
     *   successful reconnect. Declared suspend so the caller (lifecycle manager's
     *   [reconnectLaunchJob] coroutine) can acquire [HereticalAAudioStreamingSession.sessionStateMutex]
     *   and call [HereticalAAudioStreamingSession.swapSink] INLINE — within the same
     *   [reconnectLaunchJob] cancellation scope — without spawning an untracked nested launch.
     *   The previous non-suspend callback spawned a nested `scope.launch` that was NOT a child of
     *   [reconnectLaunchJob], could outlive session teardown, and leaked the native handle when
     *   [stopActiveSession] ran concurrently. Making the callback suspend eliminates the nested
     *   launch entirely.
     * @param onReconnectFailed Callback invoked when all attempts are exhausted. The caller
     *   should terminate the session (stop the pacing loop; emit AudioTrack fallback event).
     */
    suspend fun runReconnect(
        sink: HereticalAAudioSink,
        route: HereticalRouteSelection,
        requestedSampleRateHz: Int,
        requestedFormat: Int,
        deviceId: Int,
        sourceFormat: SourceFormat,
        dspActive: Boolean,
        wiredConnectedFn: () -> Boolean = { true },
        onNewSinkReady: suspend (HereticalAAudioSink) -> Unit,
        onReconnectFailed: () -> Unit,
        originDepthBits: Int = 0, // The first sink's origin depth, carried to the fresh sink
    ) = withContext(Dispatchers.IO) {

        // ── Step 1: single-entry by construction ──
        // The worker MUST NOT CAS reconnectInFlight_ here. The AAudio errorCallback / watchdog
        // Trip already CAS that same atomic false→true to win the signal slot AND wake the parked
        // producer. By the time the worker runs, the flag is ALREADY
        // true, so a worker-side tryAcquireReconnect() would ALWAYS fail and silently abort the
        // reconnect — the collision that left the rescue machinery dormant. It is removed.
        //
        // Dedup is owned entirely by the SIGNAL layer, which is airtight without the worker CAS:
        //   • the pacing thread's signalReconnectOnce() fires exactly one trySend per recovery
        //     cycle (the reconnectSignalledOnce guard, reset only by swapSink on a successful swap);
        //   • reconnectSignal is a capacity-1 Channel;
        //   • the lifecycle manager consumes it from a SINGLE sequential reconnectLaunchJob
        //     (`for (signal in reconnectSignal)`) — runReconnect is therefore invoked exactly once
        //     per disconnect cycle, never concurrently. The worker CAS guarded a two-caller race
        //     that the architecture does not permit.
        // reconnectInFlight_ stays callback-owned: signal-slot dedup + the producer's free<=0 trip
        // read. The worker does not read it.
        Log.i(TAG, "runReconnect: beginning recovery protocol " +
            "route=$route deviceId=$deviceId requestedSampleRateHz=$requestedSampleRateHz " +
            "requestedFormat=$requestedFormat")

        // ── Step 2: BT / UsbShared short-circuit ────────────────────────────────────────
        // These routes are structurally ineligible for EXCLUSIVE (HAL architecture).
        // Emit PenitentDenied immediately — no retry loop.
        if (route is HereticalRouteSelection.Bt || route is HereticalRouteSelection.UsbShared) {
            Log.w(TAG, "runReconnect: route=$route is ineligible for EXCLUSIVE reconnect — " +
                "short-circuit to PenitentDenied")
            sink.emitPosture(HereticalPosture.PenitentDenied(
                reason = com.voxmachinaaudio.player.heretical.diagnostics.AAudioRefusalReason.ROUTE_INELIGIBLE,
                phase  = com.voxmachinaaudio.player.heretical.diagnostics.RefusalPhase.MID_SESSION,
            ))
            onReconnectFailed()
            return@withContext
        }

        // ── Step 2b: WiredHeadset absent short-circuit (defense-in-depth) ─────────────
        // When the route is WiredHeadset and the wired device is no longer connected, attempting
        // the retry loop is pointless — nativeOpen will fail on every attempt and the 3-attempt
        // window (~900 ms) will be wasted before we reach PenitentDenied.
        // Short-circuit immediately: emit PenitentDenied(DEVICE_NOT_CONNECTED, MID_SESSION)
        // and call onReconnectFailed() to stop the session.
        //
        // Hermeticity: wiredConnectedFn is injected by the lifecycle/service layer so this
        // worker never imports bt.* or engine.* (charter.H1 maintained).
        //
        // Race note: the AAudio error callback may fire before onAudioDevicesRemoved flips
        // wiredConnected. This short-circuit fires on the COMMON ordering; Fix A (bounded join)
        // covers the rarer inverse ordering where wiredConnected is still true at this point.
        if (route is HereticalRouteSelection.WiredHeadset && !wiredConnectedFn()) {
            Log.w(TAG, "runReconnect: route=WiredHeadset but wired device is absent — " +
                "short-circuit to PenitentDenied(DEVICE_NOT_CONNECTED, MID_SESSION)")
            sink.emitPosture(HereticalPosture.PenitentDenied(
                reason = com.voxmachinaaudio.player.heretical.diagnostics.AAudioRefusalReason.DEVICE_NOT_CONNECTED,
                phase  = com.voxmachinaaudio.player.heretical.diagnostics.RefusalPhase.MID_SESSION,
            ))
            onReconnectFailed()
            return@withContext
        }

        // Emit Reconnecting posture before starting the loop.
        sink.emitPosture(HereticalPosture.Reconnecting)

        // A reconnect IS a (potential) route change — clear the native
        // route-outcome cache so a stale per-route entry for the PRIOR physical device cannot
        // mis-route the fresh petition. The native deviceId guard auto-flushes only on an id CHANGE;
        // a swapped device behind the SAME id is this boundary's to clear (completing the
        // native deviceId guard). After the cache is cleared, the fresh open() below re-runs the
        // full rate-equality gate and DEMOTES the posture (PenitentNative / PenitentDenied) if the
        // re-opened route no longer honors the source rate.
        HereticalAAudioSink.resetRouteCache()

        // ── Step 3: 3-attempt reconnect loop ────────────────────────────────────────────
        repeat(MAX_ATTEMPTS) { attempt ->
            Log.i(TAG, "runReconnect: attempt ${attempt + 1}/$MAX_ATTEMPTS")

            // 3a. Close the current (disconnected) sink.
            try {
                sink.close()
            } catch (t: Throwable) {
                Log.w(TAG, "runReconnect: sink.close() threw on attempt ${attempt + 1}", t)
            }

            // 3b. Open a fresh sink on the same parameters.
            val freshSink = HereticalAAudioSink(
                requestedSampleRateHz = requestedSampleRateHz,
                requestedFormat       = requestedFormat,
                channelCount          = 2,
                deviceId              = deviceId,
                originDepthBits       = originDepthBits,
            )

            val openResult = freshSink.open()
            if (openResult.isFailure) {
                // open() declines on a rate mismatch (RATE_NOT_HONORED) as well
                // as a hard open failure — either way the route no longer honors the source rate, so we
                // retry / exhaust to PenitentDenied. The posture is thereby DEMOTED truthfully (the
                // re-opened realized rate does not match → no native tier on this route).
                Log.w(TAG, "runReconnect: open() failed/declined on attempt ${attempt + 1}: " +
                    "${openResult.exceptionOrNull()?.message}")
                try { freshSink.close() } catch (_: Throwable) {}
                if (attempt < MAX_ATTEMPTS - 1) delay(BACKOFF_MS)
                return@repeat
            }
            // Rate honored on the re-opened route. The accepted tier may differ from the pre-reconnect
            // tier (e.g. EXCLUSIVE before, SHARED after a route change) — pick the posture from the
            // re-opened sharing mode below, never assume the prior tier.
            val reopenedExclusive = openResult.getOrNull()?.sharingMode ==
                HereticalAAudioSink.AAUDIO_SHARING_MODE_EXCLUSIVE

            // 3c. Start the new sink and wait for STARTED confirmation.
            val startResult = freshSink.start()
            if (startResult.isFailure) {
                Log.w(TAG, "runReconnect: start() failed on attempt ${attempt + 1}: " +
                    "${startResult.exceptionOrNull()?.message}")
                try { freshSink.close() } catch (_: Throwable) {}
                if (attempt < MAX_ATTEMPTS - 1) delay(BACKOFF_MS)
                return@repeat
            }

            // 3d. Success — emit the accepted tier's posture and hand off the fresh sink.
            // Derive real Transformation via SinkSelector.computeReconnectTransformation
            // Uses the post-open realized format
            // (requestedFormat) — the HAL opened at what we requested; sourceFormat and dspActive
            // thread through for modifier precedence (DSP > RESAMPLE > REPACK).
            val reconnectTransformation = SinkSelector.computeReconnectTransformation(
                requestedAaudioFormat = requestedFormat,
                sourceFormat = sourceFormat,
                dspActive = dspActive,
            )
            // EXCLUSIVE → PenitentGranted, SHARED-native → PenitentNative.
            val reopenedPosture = if (reopenedExclusive)
                HereticalPosture.PenitentGranted(transformation = reconnectTransformation)
            else
                HereticalPosture.PenitentNative(transformation = reconnectTransformation)
            Log.i(TAG, "runReconnect: success on attempt ${attempt + 1} — emitting $reopenedPosture")
            freshSink.emitPosture(reopenedPosture)
            onNewSinkReady(freshSink)
            return@withContext
        }

        // ── Step 5: fallback — all attempts exhausted ───────────────────────────────────
        Log.w(TAG, "runReconnect: all $MAX_ATTEMPTS attempts exhausted — emitting PenitentDenied")
        sink.emitPosture(HereticalPosture.PenitentDenied(
            reason = com.voxmachinaaudio.player.heretical.diagnostics.AAudioRefusalReason.RECONNECT_EXHAUSTED,
            phase  = com.voxmachinaaudio.player.heretical.diagnostics.RefusalPhase.MID_SESSION,
        ))
        onReconnectFailed()
    }
}
